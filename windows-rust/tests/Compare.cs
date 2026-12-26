// Both servers and all credentials are local to this test. No real clipboard access.
using System;
using System.IO;
using System.Linq;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Net.Security;
using System.Runtime.InteropServices;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Collections.Generic;
class Compare {
    [StructLayout(LayoutKind.Sequential)]
    struct Memory {
        public uint cb, faults;
        public UIntPtr peakWS,ws,peakPaged,paged,peakNon,non,commit,peakCommit,priv,privateWS;
        public ulong shared;
    }
    [DllImport("psapi.dll")] static extern bool GetProcessMemoryInfo(IntPtr p,ref Memory m,int cb);
    static Process server;
    static string id;
    static byte[] pin,token;
    static int checks;
    static void Check(bool ok,string name){
        if(!ok)throw new Exception("Failed: "+name);
        checks++;
    }
    static void Sample(string label){
        var m=new Memory();
        if(!GetProcessMemoryInfo(server.Handle,ref m,Marshal.SizeOf(m)))throw new Exception("memory");
        Console.WriteLine("{0} privateWS={1:F2} totalWS={2:F2} commit={3:F2} MiB",label,m.privateWS.ToUInt64()/1048576d,m.ws.ToUInt64()/1048576d,m.priv.ToUInt64()/1048576d);
    }
    static void Send(string command){server.StandardInput.WriteLine(command);}
    static string Receive(){
        var line=server.StandardOutput.ReadLineAsync();
        if(!line.Wait(12000)||line.Result==null)throw new Exception("No server response");
        return line.Result;
    }
    static string Ask(string command){Send(command);return Receive();}
    static void WaitState(string state,int ms=3000){
        var watch=Stopwatch.StartNew();
        while(Ask("state")!=state){if(watch.ElapsedMilliseconds>ms)throw new Exception("Waiting for "+state);Thread.Sleep(5);}
    }
    static void Stop(){
        if(server==null)return;
        if(!server.HasExited){Send("quit");if(!server.WaitForExit(3000))server.Kill();}
        server.Dispose();server=null;
    }
    static void Start(string exe){
        Stop();
        var info=new ProcessStartInfo(exe,id){UseShellExecute=false,RedirectStandardInput=true,RedirectStandardOutput=true,CreateNoWindow=true};
        var watch=Stopwatch.StartNew();
        server=Process.Start(info);
        Check(Receive()=="ready","start");
        Console.WriteLine("{0} ready {1} ms",Path.GetFileName(exe),watch.ElapsedMilliseconds);
    }
    static SslStream Open(){
        var tcp=new TcpClient{NoDelay=true};
        tcp.Connect(IPAddress.Loopback,45673);
        var stream=new SslStream(tcp.GetStream(),false,(o,c,ch,e)=>pin==null||pin.SequenceEqual(c.GetRawCertData()));
        stream.ReadTimeout=4500;stream.WriteTimeout=4500;
        stream.AuthenticateAsClient("ClipNear",null,SslProtocols.Tls12,false);
        return stream;
    }
    static bool Rejected(byte kind,byte[] bytes){
        using(var s=Open()){
            s.Write(new[]{kind}.Concat(bytes).ToArray(),0,1+bytes.Length);
            try{return s.ReadByte()<0;}catch(IOException){return true;}
        }
    }
    static byte[] Hex(string text) {
        return Enumerable.Range(0,text.Length/2).Select(i=>Convert.ToByte(text.Substring(i*2,2),16)).ToArray();
    }
    static void CancelApprovedPair(){
        var nonce=new byte[32];
        using(var rng=RandomNumberGenerator.Create())rng.GetBytes(nonce);
        Check(Ask("arm")=="ok","begin cancelled pair");
        using(var pending=Open()){
            pending.Write(new byte[]{1}.Concat(nonce).ToArray(),0,33);
            Check(pending.ReadByte()==7,"waiting for confirmation");
            using(var sha=SHA256.Create()){
                var code=BitConverter.ToString(sha.ComputeHash(pending.RemoteCertificate.GetRawCertData().Concat(nonce).ToArray()),0,6).Replace("-","");
                Check(Ask("match "+code)=="ok","approve on PC first");
            }
            Check(Ask("cancel")=="ok"&&Ask("arm")=="ok","restart while phone still waiting");
            Check(Ask("invite").Length>0,"new QR available immediately");
            Check(Ask("cancel")=="ok","clear replacement");
        }
    }
    static void Pair(bool scan=false){
        var nonce=new byte[32];
        using(var rng=RandomNumberGenerator.Create())rng.GetBytes(nonce);
        Check(Rejected(1,nonce),"closed pairing");
        Check(Ask("arm")=="ok","arm");
        byte[] invite=null, fingerprint=null;
        if(scan){
            var first=Ask("invite");
            var button=GetDlgItem(Dialog(),114);
            Check(button!=IntPtr.Zero && PostMessage(button,0x113,(IntPtr)1,IntPtr.Zero),"child timer");
            Thread.Sleep(100);
            Check(first.Length>0 && Ask("invite")==first,"button timer must not expire QR");
            var old=Hex(first.Split('|')[2]);
            Check(Ask("cancel")=="ok"&&Ask("invite")=="","cancel invite");
            Check(Ask("arm")=="ok","new invite");
            Check(Rejected(4,nonce.Concat(old).ToArray()),"reject previous invitation");
            var parts=Ask("invite").Split('|');
            Check(parts.Length==4&&parts[0]=="CN2"&&parts[1]=="192.168.1.2","QR fields");
            invite=Hex(parts[2]);fingerprint=Hex(parts[3]);
        }
        using(var s=Open()){
            pin=s.RemoteCertificate.GetRawCertData();
            var request=new[]{(byte)(scan?4:1)}.Concat(nonce).Concat(invite??new byte[0]).ToArray();
            s.Write(request,0,request.Length);
            Check(s.ReadByte()==7,"pair accepted");
            using(var sha=SHA256.Create()){
                if(scan)Check(sha.ComputeHash(pin).SequenceEqual(fingerprint)&&Ask("invite")=="","pin and consumed invitation");
                var code=BitConverter.ToString(sha.ComputeHash(pin.Concat(nonce).ToArray()),0,6).Replace("-","");
                Check(Ask("match "+code)=="ok","pair code");
            }
            s.WriteByte(3);
            token=new BinaryReader(s).ReadBytes(32);
            Check(token.Length==32,"session credential");
            s.WriteByte(4);
            Check(s.ReadByte()==5,"pair confirmation");
        }
        Check(Rejected(1,nonce),"second pair");
        Check(Rejected(2,nonce),"unknown device");
    }
    static SslStream NamedConnect(byte kind,string version="0.2.0"){
            var s=Open();
            var model=Encoding.UTF8.GetBytes("测试手机");
            var msg=new byte[]{kind}.Concat(token).Concat(new[]{(byte)model.Length}).Concat(model).ToArray();
            if(kind==7 || kind==9) msg=msg.Concat(new byte[]{(byte)version.Length}).Concat(Encoding.ASCII.GetBytes(version)).ToArray();
            s.Write(msg,0,msg.Length);
            Check(s.ReadByte()==5,"named hello");
            var n=s.ReadByte();
            Check(n>0&&n<=80&&new BinaryReader(s).ReadBytes(n).Length==n,"computer label");
            Check(Ask("model")=="true","phone label");
            return s;
    }
    static SslStream Modern(int expected,byte kind=7,string version="0.2.0"){
        var s=NamedConnect(kind,version);
        int n=s.ReadByte();
        Check(n>0 && n<=32 && Encoding.ASCII.GetString(new BinaryReader(s).ReadBytes(n))=="0.4.0-test2","desktop version");
        Check(s.ReadByte()==expected,"initial grant");
        return s;
    }
    static void LocalUpdate(){
        Check(Rejected(10,new byte[32]) && Rejected(11,new byte[32]),"unknown phone update denied");
        var file=Environment.GetEnvironmentVariable("CLIPNEAR_APK");
        foreach(byte kind in new byte[]{10,11}){
            using(var s=Open()){
                s.Write(new byte[]{kind}.Concat(token).ToArray(),0,33);
                if(String.IsNullOrEmpty(file)){Check(s.ReadByte()==8,"no bundled APK");continue;}
                var reader=new BinaryReader(s);
                Check(reader.ReadByte()==5 && IPAddress.NetworkToHostOrder(reader.ReadInt32())==17,"update code");
                Check(Encoding.ASCII.GetString(reader.ReadBytes(reader.ReadByte()))=="0.4.0-test2","update name");
                int size=IPAddress.NetworkToHostOrder(reader.ReadInt32());
                var apk=File.ReadAllBytes(file);
                Check(size==apk.Length && size<=16*1024*1024,"update size");
                using(var sha=SHA256.Create())Check(sha.ComputeHash(apk).SequenceEqual(reader.ReadBytes(32)),"update digest");
                if(kind==11) Check(reader.ReadBytes(size).SequenceEqual(apk),"exact update download");
            }
        }
        Console.WriteLine(String.IsNullOrEmpty(file) ? "PASS no bundled APK" : "PASS paired update check and download without clipboard permission");
    }
    static void RouteCheck(bool ready){
        using(var s=Open()){
            s.Write(new byte[]{12}.Concat(token).ToArray(),0,33);
            Check(s.ReadByte()==(ready?5:8),"route preflight requires idle primary");
        }
    }
    static void PreciseGrants(){
        using(var primary=Modern(10,7,"0.4.0-test2")){
            Check(Ask("allow")=="ok" && primary.ReadByte()==15,"runtime grant distinct");primary.WriteByte(0);
            Check(Ask("once")=="ok" && primary.ReadByte()==13,"one request grant distinct");primary.WriteByte(0);
            Check(Ask("hold")=="ok","pause first reader");
            using(var first=Open()){
                first.Write(new byte[]{13}.Concat(token).ToArray(),0,33);
                Check(Receive()=="reading","first request reserved grant");
                Check(primary.ReadByte()==10,"grant consumed before returning bytes");primary.WriteByte(0);
                PhonePull(false);
                Check(Ask("release")=="ok","finish first reader");
                foreach(var b in frame)Check(first.ReadByte()==b,"first request text");
            }
            PhonePull(false);
        }
        WaitState("paired");
        Console.WriteLine("PASS precise grants and concurrent one-shot requests");
    }
    static void Pictures(){
        using(var primary=Modern(10)){
            var original=Convert.FromBase64String("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGMQUDBoAAABhQDh4sQjNgAAAABJRU5ErkJggg==");
            Send("read");Check(primary.ReadByte()==1,"phone image requested");
            var reply=new byte[]{11,0,0,0,(byte)original.Length}.Concat(original).ToArray();
            primary.Write(reply,0,5);primary.Write(reply,5,original.Length);
            Check(Receive()=="image","decoded transparent phone PNG");
            Pull(primary);
            Check(Ask("once")=="ok" && primary.ReadByte()==11,"grant one request");primary.WriteByte(0);
            Check(Ask("image")=="ok","test image ready");
            using(var remote=Open()){
                remote.Write(new byte[]{13}.Concat(token).ToArray(),0,33);
                var r=new BinaryReader(remote);
                Check(r.ReadByte()==11,"desktop image");
                var size=IPAddress.NetworkToHostOrder(r.ReadInt32());
                Check(size>32 && size<2048,"small PNG");
                var png=r.ReadBytes(size);
                Check(png.Length==size && png[0]==137 && png[1]==80,"PNG bytes");
                Send("read");Check(primary.ReadByte()==10,"single grant consumed");primary.WriteByte(0);
                Check(primary.ReadByte()==1,"echo image");primary.WriteByte(11);
                var n=BitConverter.GetBytes(IPAddress.HostToNetworkOrder(size));
                primary.Write(n,0,4);primary.Write(png,0,size);
                Check(Receive()=="image","desktop image roundtrip alpha");
            }
            PhonePull(false);
            using(var denied=Open()){
                denied.Write(new byte[]{13}.Concat(token).ToArray(),0,33);
                Check(denied.ReadByte()==8,"second image denied");
            }
        }
        WaitState("paired");
        Console.WriteLine("PASS bidirectional PNG, alpha, text fallback and single-use grant");
    }
    static void UsbSleep(){
        RouteCheck(false);
        Check(Rejected(12,new byte[32]),"unpaired route denied");
        using(var wifi=Modern(10)){
            RouteCheck(true);
            Send("read");
            Check(wifi.ReadByte()==1,"pending during preflight");
            RouteCheck(false);
            wifi.Write(frame,0,frame.Length);
            Check(Receive()=="text","preflight preserved in-flight pull");
            Pull(wifi);
        }
        WaitState("paired");
        using(var offline=Open()){
            offline.Write(new byte[]{11}.Concat(token).ToArray(),0,33);
            Check(offline.ReadByte()==8,"no update without primary");
        }
        using(var s=Modern(10,9)){
            Check(s.ReadByte()==10,"USB initial status");
            s.WriteByte(9);
            for(int i=0;i<50 && Ask("sleep")!="yes";i++)Thread.Sleep(20);
            Check(Ask("sleep")=="yes","USB sleep entered");
            LocalUpdate();
            RouteCheck(false);
            Send("read");Check(s.ReadByte()==10,"check screen state before pull");s.WriteByte(9);
            Check(Receive()=="denied","standby shortcut not replayed");
            Check(Ask("sleep")=="yes","preflight preserves standby");
            Check(Ask("allow")=="ok","grant while sleeping");
            Thread.Sleep(66000);
            Check(Ask("sleep")=="yes" && Ask("health")=="online","survived former idle timeout");
            using(var wake=Open()){
                wake.Write(new byte[]{8}.Concat(token).ToArray(),0,33);
                Check(wake.ReadByte()==5 && s.ReadByte()==11,"wake same connection and sync grant");
                s.WriteByte(0);
            }
            Pull(s);
            Check(Ask("sleep")=="no","USB awake");
            Check(Ask("deny")=="ok" && s.ReadByte()==10,"revoke after wake");
            s.WriteByte(9);
        }
        WaitState("paired");
        using(var s=Modern(10,9)){
            Check(s.ReadByte()==10,"USB reconnect");
            s.WriteByte(0);
            Pull(s);
        }
        WaitState("paired");
        int baseline=int.Parse(Ask("switches"));
        for(int i=0;i<12;i++){
            using(var wifi=Modern(10)){
                RouteCheck(true);
                using(var usb=Modern(10,9)){
                    Check(usb.ReadByte()==10,"USB handover status");
                    Check(int.Parse(Ask("switches"))==baseline+i+1,"verified handover counted");
                    usb.WriteByte(0);
                    Pull(usb);
                }
            }
            WaitState("paired");
            using(var fallback=Modern(10)) Pull(fallback);
            Check(int.Parse(Ask("switches"))==baseline+i+1,"ordinary reconnect excluded");
            WaitState("paired");
        }
        Console.WriteLine("PASS USB sleep, wake, disconnect and 12 handovers with fallback");
    }
    static void ModernSession(string exe){
        using(var s=Modern(10)){
            using(var probe=Open()){
                probe.Write(new byte[]{8}.Concat(token).ToArray(),0,33);
                Check(probe.ReadByte()==5 && s.ReadByte()==10,"wake checks primary without reading");
                s.WriteByte(9);
            }
            Check(Ask("allow")=="ok" && s.ReadByte()==11,"temporary status");s.WriteByte(0);
            Pull(s);
        }
        Start(exe);
        using(var s=Modern(10)){
            Check(Ask("always")=="ok" && s.ReadByte()==12,"persist permission");s.WriteByte(0);
        }
        Start(exe);
        using(var s=Modern(12)){
            PhonePull(true);
            Check(Ask("deny")=="ok" && s.ReadByte()==10,"revoke persistent");s.WriteByte(0);
            PhonePull(false);
            Check(Ask("diag")=="yes","version and last transfer");
        }
        Start(exe);
        using(var s=Modern(10)){Check(Ask("always")=="ok" && s.ReadByte()==12,"regrant");s.WriteByte(0);}
        var grantPath=Path.Combine(Path.GetTempPath(),"clipnear-lab-"+id,"allow.bin");
        var previous=File.ReadAllBytes(grantPath);
        Check(Ask("forget")=="ok","forget persistent");
        Check(!File.Exists(Path.Combine(Path.GetTempPath(),"clipnear-lab-"+id,"allow.bin")),"cleared persisted permission");
        Pair(true);
        Stop();
        File.WriteAllBytes(grantPath,previous);
        Start(exe);
        using(var s=Modern(10)){
            PhonePull(false);
            for(int i=0;i<1000;i++) Pull(s);
        }
        WaitState("paired");
        Console.WriteLine("PASS wake probe, status, persistent grant, revocation, diagnostics and re-pair");
    }
    static void NamedSession(){
        using(var s=NamedConnect(5)){
            Pull(s);
        }
        WaitState("paired");
        Check(Ask("model")=="false","label cleared");
    }
    static SslStream Connect(){
        var s=Open();
        s.Write(new byte[]{2}.Concat(token).ToArray(),0,33);
        Check(s.ReadByte()==5,"pinned reconnect");
        return s;
    }
    static readonly byte[] payload=Encoding.UTF8.GetBytes("测试文 🍏");
    static readonly byte[] frame=new byte[]{1,0,(byte)payload.Length}.Concat(payload).ToArray();
    static void Pull(SslStream s){
        Send("read");Check(s.ReadByte()==1,"pull");
        s.Write(frame,0,frame.Length);Check(Receive()=="text","UTF-8");
    }
    [DllImport("user32.dll",CharSet=CharSet.Unicode)] static extern IntPtr FindWindowEx(IntPtr parent,IntPtr after,string cls,string title);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr h,out uint pid);
    [DllImport("user32.dll")] static extern bool PostMessage(IntPtr h,uint msg,IntPtr wp,IntPtr lp);
    [DllImport("user32.dll")] static extern IntPtr GetDlgItem(IntPtr h,int id);
    static IntPtr Dialog(){
        // Only the hidden test dialog, never broadcast to the desktop.
        var h=IntPtr.Zero;
        while((h=FindWindowEx(IntPtr.Zero,h,"#32770",null))!=IntPtr.Zero){
            uint pid;
            GetWindowThreadProcessId(h,out pid);
            if(pid!=server.Id)continue;
            return h;
        }
        throw new Exception("Missing test dialog");
    }
    [DllImport("user32.dll")] static extern bool RegisterHotKey(IntPtr h,int id,uint mods,uint key);
    [DllImport("user32.dll")] static extern bool UnregisterHotKey(IntPtr h,int id);
    [DllImport("user32.dll")] static extern IntPtr SendMessageW(IntPtr h,uint msg,IntPtr wp,IntPtr lp);
    static void Hotkeys(string exe){
        var h=Dialog();
        var key=GetDlgItem(h,122);
        var mods=GetDlgItem(h,121);
        var path=Path.Combine(Path.GetTempPath(),"clipnear-lab-"+id,"hotkey.dat");
        Check(RegisterHotKey(IntPtr.Zero,90,7,0x7a),"reserve test shortcut");
        try{
            SendMessageW(mods,0x14e,(IntPtr)3,IntPtr.Zero);
            SendMessageW(key,0x14e,(IntPtr)46,IntPtr.Zero);
            PostMessage(h,0x111,(IntPtr)123,IntPtr.Zero);
            for(int i=0;i<100 && SendMessageW(key,0x147,IntPtr.Zero,IntPtr.Zero).ToInt32()!=43;i++)Thread.Sleep(10);
            Check(SendMessageW(key,0x147,IntPtr.Zero,IntPtr.Zero).ToInt32()==43 && !File.Exists(path),"conflict rollback");
            Check(!RegisterHotKey(IntPtr.Zero,91,3,0x77),"original shortcut remains bound");
        } finally { UnregisterHotKey(IntPtr.Zero,90);UnregisterHotKey(IntPtr.Zero,91); }
        SendMessageW(mods,0x14e,(IntPtr)3,IntPtr.Zero);
        SendMessageW(key,0x14e,(IntPtr)46,IntPtr.Zero);
        PostMessage(h,0x111,(IntPtr)123,IntPtr.Zero);
        for(int i=0;i<100&&!File.Exists(path);i++)Thread.Sleep(10);
        Start(exe);
        h=Dialog();
        Check(SendMessageW(GetDlgItem(h,122),0x147,IntPtr.Zero,IntPtr.Zero).ToInt32()==46,"saved selection");
        PostMessage(h,0x111,(IntPtr)124,IntPtr.Zero);
        for(int i=0;i<100&&SendMessageW(GetDlgItem(h,122),0x147,IntPtr.Zero,IntPtr.Zero).ToInt32()!=43;i++)Thread.Sleep(10);
        Check(File.ReadAllBytes(path).SequenceEqual(new byte[]{3,0x77}),"restore lab default");
        using(var locked=new FileStream(path,FileMode.Open,FileAccess.Read,FileShare.Read)){
            key=GetDlgItem(h,122);
            SendMessageW(GetDlgItem(h,121),0x14e,(IntPtr)3,IntPtr.Zero);
            SendMessageW(key,0x14e,(IntPtr)46,IntPtr.Zero);
            PostMessage(h,0x111,(IntPtr)123,IntPtr.Zero);
            for(int i=0;i<100 && SendMessageW(key,0x147,IntPtr.Zero,IntPtr.Zero).ToInt32()!=43;i++)Thread.Sleep(10);
            Check(SendMessageW(key,0x147,IntPtr.Zero,IntPtr.Zero).ToInt32()==43,"write failure rollback");
            try{
                Check(!RegisterHotKey(IntPtr.Zero,91,3,0x77),"old shortcut still registered");
                Check(RegisterHotKey(IntPtr.Zero,90,7,0x7a),"new shortcut released");
            }finally{UnregisterHotKey(IntPtr.Zero,90);UnregisterHotKey(IntPtr.Zero,91);}
        }
        Console.WriteLine("PASS hotkey conflict, rollback, restart, reset and write failure");
    }
    static void Resume(int reason){
        Check(PostMessage(Dialog(),0x218,(IntPtr)reason,IntPtr.Zero),"WM_POWERBROADCAST");
    }
    [DllImport("kernel32.dll")] static extern bool SetHandleInformation(IntPtr handle,uint mask,uint flags);
    static void Discovery(string exe){
        var endpoint=new IPEndPoint(IPAddress.Loopback,45673);
        using(var occupied=new UdpClient(endpoint)){
            // Redirected child processes must not inherit the conflicting socket.
            Check(SetHandleInformation(occupied.Client.Handle,1,0),"non-inheritable UDP handle");
            Start(exe);
            WaitState("paired");
            using(var s=Connect())Pull(s);
            WaitState("paired");
        }
        using(var client=new UdpClient(AddressFamily.InterNetwork)){
            var data=Encoding.ASCII.GetBytes("ClipNear/1?");
            var watch=Stopwatch.StartNew();
            do {
                client.Send(data,data.Length,endpoint);
                if(!client.Client.Poll(250000,SelectMode.SelectRead))continue;
                IPEndPoint from=null;
                byte[] reply;
                try{reply=client.Receive(ref from);}
                catch(SocketException e) when(e.SocketErrorCode==SocketError.ConnectionReset){
                    Thread.Sleep(100);continue;
                }
                Check(endpoint.Equals(from)&&Encoding.ASCII.GetString(reply)=="ClipNear/1!","discovery response");
                Console.WriteLine("PASS discovery recovered after UDP port conflict");
                return;
            } while(watch.ElapsedMilliseconds<6000);
            throw new Exception("Discovery did not recover");
        }
    }
    static void PhonePull(bool allowed){
        using(var s=Open()){
            s.Write(new byte[]{3}.Concat(token).ToArray(),0,33);
            if(!allowed){Check(s.ReadByte()==8,"desktop pull denied");return;}
            foreach(var b in frame)Check(s.ReadByte()==b,"desktop pull frame");
        }
    }
    static void ReverseText(){
        using(var primary=Connect()){
            PhonePull(false);
            Check(Ask("allow")=="ok","enable desktop pull");
            Check(Rejected(3,new byte[32]),"unknown phone denied");
            PhonePull(true);
            Pull(primary);
            using(var pending=Open()){
                Check(Ask("hold")=="ok","hold desktop read");
                pending.Write(new byte[]{3}.Concat(token).ToArray(),0,33);
                Check(Receive()=="reading","desktop read started");
                Check(Ask("deny")=="ok"&&Ask("allow")=="ok","replace grant");
                Check(Ask("release")=="ok","release desktop read");
                Check(pending.ReadByte()==8,"revoked request cannot use a new grant");
            }
            PhonePull(true);
            Check(Ask("deny")=="ok","disable desktop pull");
            PhonePull(false);
            Pull(primary);
            Check(Ask("allow")=="ok","enable before disconnect");
        }
        WaitState("paired");
        PhonePull(false);
        Check(Ask("deny")=="ok","reset sharing");
        Console.WriteLine("PASS desktop pull, opt-in, revocation, offline and unchanged primary link");
    }
    static void Protocol(){
        WaitState("paired");
        using(var s=Connect()){
            Resume(18); // PBT_APMRESUMEAUTOMATIC
            Check(s.ReadByte()==0,"automatic resume probe");
            s.WriteByte(0);
            Resume(7); // PBT_APMRESUMESUSPEND
            Check(s.ReadByte()==0,"interactive resume probe");
            Send("read");Check(Ask("read")=="busy","concurrent pull");
            s.WriteByte(0);Check(s.ReadByte()==1,"pending pull");
            s.Write(frame,0,3);s.Write(frame,3,payload.Length);Check(Receive()=="text","fragmented UTF-8");
            for(byte i=2;i<=7;i++){
                Send("read");Check(s.ReadByte()==1,"request status");
                s.WriteByte(i);Check(Receive()=="denied","denial");
            }
        }
        WaitState("paired");
        using(var s=Connect()){
            Check(Ask("probe")=="ok"&&s.ReadByte()==0,"network probe");
            WaitState("paired",6500);
            Check(Ask("health")=="timeout","unresponsive peer cleared");
        }
        using(var s=Connect()){
            Check(Ask("health")=="online","recovered after timeout");
            PostMessage(Dialog(),0x111,(IntPtr)125,IntPtr.Zero);
            Check(s.ReadByte()==0 && Ask("health")=="checking","manual probe without read");
            Send("read");
            Thread.Sleep(3250);
            s.WriteByte(0);
            Check(Receive()=="denied","expired pull discarded");
            Pull(s);
        }
        using(var s=Connect()){Send("read");Check(s.ReadByte()==1,"pending");}
        Check(Receive()=="dropped","cancel request");
        using(var s=Connect()){
            Check(Ask("probe")=="ok"&&s.ReadByte()==0,"no replay");
            s.WriteByte(0);Pull(s);
        }
        WaitState("paired");
        // Text has arrived, but the user has not released the shortcut yet.
        using(var old=Connect()){
            Pull(old);
            Check(Ask("current")=="true","allow same connection");
            using(var fresh=Connect()){
                Check(Ask("current")=="false","reject queued text after connection replacement");
                Pull(fresh);
                Check(Ask("current")=="true","allow fresh request");
            }
        }
        Console.WriteLine("PASS probes, timeouts, denials, pending request, reconnect, no replay");
    }
    static void Reconnect(){
        WaitState("paired");
        var times=new List<long>();
        Sample("before reconnects");
        for(int i=0;i<100;i++){
            var watch=Stopwatch.StartNew();
            using(var s=Connect()){
                Check(Ask("probe")=="ok"&&s.ReadByte()==0,"reconnect probe");
                s.WriteByte(0);
                Pull(s);
                times.Add(watch.ElapsedMilliseconds);
            }
            WaitState("paired");
        }
        times.Sort();
        Console.WriteLine("100 reconnects through first pull: p50={0} p95={1} max={2} ms",times[49],times[94],times[99]);
        Sample("after reconnects");
    }
    static void Benchmark(){
        var timings=new List<double>();
        Sample("offline");
        for(int n=0;n<40;n++){
            using(var s=Connect()){
                if(n==0){
                    Thread.Sleep(1000);Sample("connected");
                    var before=server.TotalProcessorTime;Thread.Sleep(3000);server.Refresh();
                    Console.WriteLine("idle 3s CPU {0:F2} ms",(server.TotalProcessorTime-before).TotalMilliseconds);
                }
                for(int j=0;j<10;j++){
                    var watch=Stopwatch.StartNew();Pull(s);timings.Add(watch.Elapsed.TotalMilliseconds);
                    Thread.Sleep(5);
                }
                if(n%10==9)Sample("pulls="+timings.Count);
                if(n==39){Thread.Sleep(2500);Sample("idle");}
            }
            WaitState("paired");
        }
        timings.Sort();Console.WriteLine("400 loopback pulls: median {0:F3} ms, p95 {1:F3} ms",timings[199],timings[379]);
    }
    static void Cleanup(){
        Stop();
        var dir=Path.Combine(Path.GetTempPath(),"clipnear-lab-"+id);
        if(Directory.Exists(dir)){
            foreach(var name in new[]{"pc.bin","phone.bin","hotkey.dat","allow.bin"})File.Delete(Path.Combine(dir,name));
            Directory.Delete(dir);
        }
        pin=null;token=null;
    }
    static int Main(string[] args){
        id=Guid.NewGuid().ToString("N");
        try{
            bool reverse=args.Length>2;
            Start(args[1]);Hotkeys(args[1]);CancelApprovedPair();
            Start(args[0]);Pair();
            Discovery(args[1]);ReverseText();Protocol();Reconnect();
            Start(args[0]);using(var s=Connect())Pull(s);
            Console.WriteLine("PASS C# -> Rust -> C#");
            Start(args[reverse?0:1]);Benchmark();
            Check(Ask("forget")=="ok"&&Rejected(2,token),"revoke");
            Cleanup();id=Guid.NewGuid().ToString("N");
            Start(args[1]);Pair(true);NamedSession();ModernSession(args[1]);PreciseGrants();Pictures();UsbSleep();
            Start(args[reverse?1:0]);Benchmark();
            if(reverse){Start(args[0]);using(var s=Connect())Pull(s);}
            Start(args[1]);using(var s=Connect())Pull(s);
            Console.WriteLine("PASS Rust -> C# -> Rust");
            if(reverse){
                Start(args[1]);using(var s=NamedConnect(6)){
                    s.ReadTimeout=66000;
                    for(int i=1;i<=3;i++){
                        var watch=Stopwatch.StartNew();
                        Check(s.ReadByte()==0,"idle heartbeat");
                        var expected=i==2?60000:30000;
                        Check(Math.Abs(watch.ElapsedMilliseconds-expected)<4500,"heartbeat interval "+watch.ElapsedMilliseconds+" ms");
                        s.WriteByte((byte)(i==1?9:0));
                        Sample("heartbeat "+i);
                    }
                    Pull(s);
                    Console.WriteLine("PASS idle heartbeat and subsequent pull");
                }
            }
            Console.WriteLine("PASS "+checks+" assertions");
            return 0;
        }catch(Exception e){Console.Error.WriteLine(e.GetType().Name+" "+e.Message);return 1;}
        finally{Cleanup();}
    }
}
