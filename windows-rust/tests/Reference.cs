// Compile with v0.1.2 Link.cs and Desktop.cs using the test port and a spare hotkey.
using System;
using System.IO;
using System.Threading;
using System.Windows.Forms;
namespace ClipNear {
    static class Reference {
        [STAThread] static void Main(string[] args) {
            var dir=Path.Combine(Path.GetTempPath(),"clipnear-lab-"+Guid.ParseExact(args[0],"N").ToString("N"));
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            var link=new Link(dir,true);
            var panel=new Desktop(link);
            panel.StartServices();
            new Thread(()=>{
                bool armed=false;
                string actual=null;
                var matched=new ManualResetEventSlim();
                link.AcceptPair=()=>armed;
                link.Approve=code=>{ actual=code; return matched.Wait(5000); };
                Console.WriteLine("ready");
                string command;
                while((command=Console.ReadLine())!=null && command!="quit"){
                    switch(command){
                        case "state": Console.WriteLine(link.Online?"online":link.Paired?"paired":"new");break;
                        case "probe": link.CheckConnection();Console.WriteLine("ok");break;
                        case "arm": armed=true;Console.WriteLine("ok");break;
                        case "forget": link.Forget();Console.WriteLine("ok");break;
                        case "read":
                            if(!link.Request((v,e)=>Console.WriteLine(e==null?(v=="测试文 🍏"?"text":"mismatch"):e.Contains("中断")?"dropped":"denied"))) Console.WriteLine("busy");
                            break;
                        default:
                            if(!SpinWait.SpinUntil(()=>actual!=null,3000)||command!="match "+actual)throw new Exception("SAS");
                            matched.Set();Console.WriteLine("ok");break;
                    }
                }
                panel.BeginInvoke(new Action(Application.ExitThread));
            }){IsBackground=true}.Start();
            Application.Run();
            link.Dispose();
            panel.Dispose();
        }
    }
}
