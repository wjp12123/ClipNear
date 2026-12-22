using System;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Net.Security;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Linq;

namespace ClipNear {
    // Runs with isolated state and loopback TCP only. Does not type or touch a clipboard.
    internal static class LinkTests {
        static void Check(bool value,string name) {
            if(!value) throw new Exception("FAILED: "+name);
            Console.WriteLine("PASS "+name);
        }
        static byte[] Read(Stream s,int count) {
            var bytes=new byte[count];
            int n=0;
            while(n<count) {
                int got=s.Read(bytes,n,count-n);
                if(got<=0) throw new EndOfStreamException();
                n+=got;
            }
            return bytes;
        }
        static SslStream Open() {
            var client=new TcpClient();
            client.Connect(IPAddress.Loopback,Link.Port);
            var s=new SslStream(client.GetStream(),false,(o,c,ch,e)=>true);
            s.ReadTimeout=4000; s.WriteTimeout=4000;
            s.AuthenticateAsClient("ClipNear",null,SslProtocols.Tls12,false);
            return s;
        }
        static bool Denied(int kind,byte[] data) {
            using(var s=Open()) {
                s.Write(new[]{(byte)kind}.Concat(data).ToArray(),0,33);
                try { return s.ReadByte()==-1; } catch(IOException) { return true; }
            }
        }
        static bool Wait(Func<bool> predicate) { return SpinWait.SpinUntil(predicate,3000); }
        static void Main(string[] args) {
            string folder=Path.Combine(args[0],Guid.NewGuid().ToString("N"));
            byte[] token;
            byte[] nonce=new byte[32];
            using(var rng=RandomNumberGenerator.Create()) rng.GetBytes(nonce);
            using(var link=new Link(folder,true)) {
                link.Start();
                Check(Denied(1,nonce),"closed pairing");
                bool match=false;
                string code="";
                link.AcceptPair=()=>true;
                link.Approve=sas=>match=sas==code;
                using(var s=Open()) {
                    using(var hash=SHA256.Create()) {
                        var fingerprint=hash.ComputeHash(s.RemoteCertificate.GetRawCertData().Concat(nonce).ToArray());
                        code=BitConverter.ToString(fingerprint,0,6).Replace("-","");
                    }
                    s.Write(new byte[]{1}.Concat(nonce).ToArray(),0,33);
                    Check(s.ReadByte()==7,"pair enabled");
                    s.WriteByte(3);
                    token=Read(s,32);
                    s.WriteByte(4);
                    Check(s.ReadByte()==5 && match && link.Paired,"pair and verify");
                }
                Check(Denied(1,nonce),"second peer refused");
            }
            using(var link=new Link(folder,true)) {
                link.Start();
                Check(link.Paired && !link.Online,"restart state");
                Check(Denied(2,nonce) && !link.Online,"unknown device refused");
                using(var s=Open()) {
                    s.Write(new byte[]{2}.Concat(token).ToArray(),0,33);
                    Check(s.ReadByte()==5 && link.Online,"reconnect");
                    link.CheckConnection();
                    Check(s.ReadByte()==0,"wake checks connection without clipboard access");
                    string expected="ClipNear 模拟测试 🍏";
                    var payload=Encoding.UTF8.GetBytes(expected);
                    string response=null, error=null;
                    var done=new ManualResetEventSlim();
                    Check(link.Request((text,err)=>{ response=text; error=err; done.Set(); }),"request");
                    Check(!link.Request((text,err)=>{}),"parallel request refused");
                    s.WriteByte(0);
                    Check(s.ReadByte()==1,"one pull");
                    s.Write(new byte[]{1,0,(byte)payload.Length},0,3);
                    s.Write(payload,0,payload.Length);
                    Check(done.Wait(3000) && response==expected && error==null,"UTF-8 round trip");
                    foreach(byte status in new byte[]{2,3,4,5,6,7}) {
                        done.Reset();
                        if(!link.Request((text,err)=>{response=text;error=err;done.Set();}) || s.ReadByte()!=1)
                            throw new Exception("Missing request");
                        s.WriteByte(status);
                        Check(done.Wait(3000) && response==null && error!=null && link.Online,"denial "+status);
                    }
                }
                Check(Wait(()=>!link.Online),"pause");
                using(var s=Open()) {
                    s.Write(new byte[]{2}.Concat(token).ToArray(),0,33);
                    Check(s.ReadByte()==5 && link.Online,"connect after pause");
                    link.CheckConnection();
                    Check(s.ReadByte()==0,"network change sends only a ping");
                    Check(SpinWait.SpinUntil(()=>!link.Online,10500),"unresponsive peer removed");
                }
                using(var s=Open()) {
                    s.Write(new byte[]{2}.Concat(token).ToArray(),0,33);
                    Check(s.ReadByte()==5 && link.Online,"reconnect after timeout");
                    var done=new ManualResetEventSlim();
                    bool failed=false;
                    Check(link.Request((text,err)=>{failed=text==null && err!=null;done.Set();}) && s.ReadByte()==1,"start pull before disconnect");
                    s.Close();
                    Check(done.Wait(2500) && failed,"disconnect cancels incomplete pull");
                }
                using(var s=Open()) {
                    s.Write(new byte[]{2}.Concat(token).ToArray(),0,33);
                    Check(s.ReadByte()==5 && link.Online,"fresh session");
                    link.CheckConnection();
                    Check(s.ReadByte()==0,"no replay of previous pull");
                    s.WriteByte(0);
                }
                link.Forget();
                Check(!link.Paired && Denied(2,token),"revocation");
            }
            foreach(string name in new[]{"pc.bin","phone.bin"}) File.Delete(Path.Combine(folder,name));
            Directory.Delete(folder);
        }
    }
}
