using System;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Net.Security;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Threading;

namespace ClipNear {
    // A single paired peer. The TLS certificate is pinned by the phone.
    internal class Link : IDisposable {
        public const int Port = 43782;
        public const int Limit = 16384;
        readonly string dir;
        readonly X509Certificate2 cert;
        readonly TcpListener listener;
        UdpClient discovery;
        readonly object gate = new object();
        readonly SemaphoreSlim slots = new SemaphoreSlim(4);
        volatile bool closed;
        byte[] deviceHash;
        Peer active;
        int pairing;
        public Func<bool> AcceptPair;
        public Func<string,bool> Approve;
        public Action Changed = delegate {};
        public bool Paired { get { lock(gate) return deviceHash != null; } }
        public bool Online { get { lock(gate) return active != null; } }

        public Link(string folder,bool testLoopback=false) {
            listener=new TcpListener(testLoopback?IPAddress.Loopback:IPAddress.Any,Port);
            dir = folder;
            Directory.CreateDirectory(dir);
            cert = LoadCertificate();
            if (File.Exists(Path.Combine(dir,"phone.bin"))) deviceHash = Load("phone.bin");
        }
        byte[] Load(string name) {
            return ProtectedData.Unprotect(File.ReadAllBytes(Path.Combine(dir,name)),null,DataProtectionScope.CurrentUser);
        }
        void Save(string name,byte[] bytes) {
            string path = Path.Combine(dir,name);
            File.WriteAllBytes(path+".tmp",ProtectedData.Protect(bytes,null,DataProtectionScope.CurrentUser));
            if(File.Exists(path)) File.Replace(path+".tmp",path,null);
            else File.Move(path+".tmp",path);
        }
        X509Certificate2 LoadCertificate() {
            if(!File.Exists(Path.Combine(dir,"pc.bin"))) {
                using(var rsa = new RSACng(2048)) {
                    var request = new CertificateRequest("CN=ClipNear",rsa,HashAlgorithmName.SHA256,RSASignaturePadding.Pkcs1);
                    request.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature | X509KeyUsageFlags.KeyEncipherment,true));
                    using(var x = request.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1),DateTimeOffset.UtcNow.AddYears(10)))
                        Save("pc.bin",x.Export(X509ContentType.Pfx));
                }
            }
            return new X509Certificate2(Load("pc.bin"),(string)null,X509KeyStorageFlags.UserKeySet);
        }
        public void Start() {
            listener.ExclusiveAddressUse = true;
            listener.Start(4);
            new Thread(Accept){IsBackground=true}.Start();
            if(IPAddress.IsLoopback(((IPEndPoint)listener.LocalEndpoint).Address)) return;
            try {
                discovery = new UdpClient(Port);
                new Thread(Discover){IsBackground=true}.Start();
            } catch(SocketException) { /* direct connection still works */ }
        }
        internal static bool Local(IPAddress addr) {
            byte[] a=addr.GetAddressBytes();
            return a.Length==4 && (a[0]==10 || (a[0]==192 && a[1]==168) ||
                (a[0]==172 && a[1]>=16 && a[1]<32) || a[0]==127 || (a[0]==169 && a[1]==254));
        }
        void Discover() {
            var query=Encoding.ASCII.GetBytes("ClipNear/1?");
            var answer=Encoding.ASCII.GetBytes("ClipNear/1!");
            while(!closed) {
                try {
                    IPEndPoint from=null;
                    var data=discovery.Receive(ref from);
                    if(Paired && Local(from.Address) && query.SequenceEqual(data))
                        discovery.Send(answer,answer.Length,from);
                } catch(SocketException) { if(!closed) Thread.Sleep(500); }
                catch(ObjectDisposedException) { return; }
            }
        }
        void Accept() {
            while(!closed) {
                try {
                    var tcp=listener.AcceptTcpClient();
                    if(!Local(((IPEndPoint)tcp.Client.RemoteEndPoint).Address) || !slots.Wait(0)) { tcp.Dispose(); continue; }
                    ThreadPool.QueueUserWorkItem(delegate {
                        try { using(tcp) Serve(tcp); }
                        catch(Exception e) when(e is IOException || e is SocketException || e is AuthenticationException || e is InvalidOperationException || e is CryptographicException || e is System.ComponentModel.Win32Exception || e is UnauthorizedAccessException) {}
                        finally { slots.Release(); }
                    });
                } catch(SocketException) { if(!closed) Thread.Sleep(500); }
                catch(ObjectDisposedException) { return; }
            }
        }
        static byte[] Read(Stream stream,int n) {
            var b=new byte[n];
            for(int i=0;i<n;) {
                int read=stream.Read(b,i,n-i);
                if(read<=0) throw new EndOfStreamException();
                i+=read;
            }
            return b;
        }
        static byte[] Hash(byte[] bytes) { using(var sha=SHA256.Create()) return sha.ComputeHash(bytes); }
        static bool Same(byte[] a,byte[] b) {
            if(a==null || a.Length!=b.Length) return false;
            int diff=0;
            for(int i=0;i<a.Length;i++) diff |= a[i]^b[i];
            return diff==0;
        }
        public void Forget() {
            lock(gate) {
                File.Delete(Path.Combine(dir,"phone.bin"));
                deviceHash=null;
                if(active!=null) active.Stop();
                active=null;
            }
            Changed();
        }
        void Serve(TcpClient tcp) {
            tcp.NoDelay=true;
            tcp.ReceiveTimeout=tcp.SendTimeout=8000;
            using(var s=new SslStream(tcp.GetStream(),false)) {
                s.AuthenticateAsServer(cert,false,SslProtocols.Tls12,false);
                int kind=s.ReadByte();
                if(kind!=1 && kind!=2) return;
                var data=Read(s,32);
                if(kind==1) {
                    if(AcceptPair==null || !AcceptPair()) return;
                    if(Paired || Interlocked.CompareExchange(ref pairing,1,0)!=0) return;
                    try {
                        s.WriteByte(7);
                        var id=Hash(cert.RawData.Concat(data).ToArray());
                        var code=BitConverter.ToString(id,0,6).Replace("-","");
                        if(Approve==null || !Approve(code) || closed) return;
                        // Phone confirms the same code before it will accept a token.
                        s.ReadTimeout=90000;
                        if(s.ReadByte()!=3) return;
                        var token=new byte[32];
                        using(var rng=RandomNumberGenerator.Create()) rng.GetBytes(token);
                        s.Write(token,0,token.Length);
                        if(s.ReadByte()!=4 || closed) return;
                        lock(gate) {
                            if(deviceHash!=null) return;
                            deviceHash=Hash(token);
                            try { Save("phone.bin",deviceHash); } catch { deviceHash=null; throw; }
                        }
                        s.WriteByte(5);
                        Changed();
                    } finally { Interlocked.Exchange(ref pairing,0); }
                    return;
                }
                var peer=new Peer(tcp);
                lock(gate) {
                    if(closed || !Same(deviceHash,Hash(data))) return;
                    if(active!=null) active.Stop();
                    active=peer;
                }
                try {
                    s.WriteByte(5); Changed();
                    peer.Run(s);
                } finally {
                    lock(gate) { if(active==peer) active=null; }
                    peer.Stop(); Changed();
                }
            }
        }
        public bool Request(Action<string,string> done) {
            lock(gate) return active!=null && active.Request(done);
        }
        public void CheckConnection() {
            lock(gate) { if(active!=null) active.Probe(); }
        }
        public void Dispose() {
            closed=true; listener.Stop(); if(discovery!=null) discovery.Close();
            lock(gate) { if(active!=null) active.Stop(); }
            cert.Dispose();
        }
        class Peer {
            readonly TcpClient tcp;
            readonly AutoResetEvent signal=new AutoResetEvent(false);
            Action<string,string> pending;
            bool stopped;
            public Peer(TcpClient client) { tcp=client; }
            public void Probe() {
                lock(this) { if(!stopped && pending==null) signal.Set(); }
            }
            public bool Request(Action<string,string> callback) {
                lock(this) {
                    if(stopped || pending!=null) return false;
                    pending=callback; signal.Set(); return true;
                }
            }
            public void Stop() {
                Action<string,string> done;
                lock(this) {
                    if(stopped) return;
                    stopped=true; done=pending; pending=null; signal.Set(); tcp.Close();
                }
                if(done!=null) done(null,"连接已中断，请重试");
            }
            public void Run(SslStream s) {
                try {
                    var first=new byte[1];
                    while(true) {
                        // Also wake on disconnect so Pause on the phone takes effect immediately.
                        var response=s.ReadAsync(first,0,1);
                        int ev=WaitHandle.WaitAny(new WaitHandle[] {signal,((IAsyncResult)response).AsyncWaitHandle},30000);
                        bool read;
                        lock(this) { if(stopped) return; read=ev==0 && pending!=null; }
                        if(ev==1) { response.GetAwaiter().GetResult(); return; }
                        s.WriteByte(read?(byte)1:(byte)0);
                        if(!((IAsyncResult)response).AsyncWaitHandle.WaitOne(8000) || response.GetAwaiter().GetResult()!=1) return;
                        int status=first[0];
                        response.Dispose();
                        if(!read) { if(status!=0) return; continue; }
                        string value=null,error=null;
                        switch(status) {
                            case 1:
                                var len=Read(s,2);
                                int size=256*len[0]+len[1];
                                if(size<1 || size>Limit) return;
                                value=new UTF8Encoding(false,true).GetString(Read(s,size));
                                break;
                            case 2: error="请解锁手机后重试"; break;
                            case 3: error="剪贴板为空、无权读取或不是文字"; break;
                            case 4: error="手机未能取得焦点，请检查悬浮窗权限"; break;
                            case 5: error="已阻止传输标为敏感的内容"; break;
                            case 6: error="文本超过 16 KiB"; break;
                            case 7: error="仅支持单行文字，请移除换行、制表符或控制字符"; break;
                            default: return;
                        }
                        Action<string,string> done;
                        lock(this) { done=pending; pending=null; }
                        if(done!=null) done(value,error);
                    }
                } catch(DecoderFallbackException) {}
                finally { Stop(); signal.Dispose(); }
            }
        }
    }
}
