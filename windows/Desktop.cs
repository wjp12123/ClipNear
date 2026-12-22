using System;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

[assembly:System.Reflection.AssemblyVersion("0.1.2.0")]

namespace ClipNear {
    internal static class KeysIn {
        [DllImport("user32.dll")] public static extern bool RegisterHotKey(IntPtr window,int id,uint flags,uint key);
        [DllImport("user32.dll")] public static extern bool UnregisterHotKey(IntPtr window,int id);
        [DllImport("user32.dll")] internal static extern IntPtr GetForegroundWindow();
        [StructLayout(LayoutKind.Sequential)]
        struct GuiInfo {
            public int size,flags;
            public IntPtr active,focus,capture,menu,move,caret;
            public int left,top,right,bottom;
        }
        [DllImport("user32.dll")] static extern bool GetGUIThreadInfo(uint id,ref GuiInfo info);
        public static IntPtr Focus() {
            var info=new GuiInfo { size=Marshal.SizeOf(typeof(GuiInfo)) };
            return GetGUIThreadInfo(0,ref info)?info.focus:IntPtr.Zero;
        }
        [DllImport("user32.dll")] static extern short GetAsyncKeyState(int key);
        [DllImport("user32.dll")] static extern uint SendInput(uint count,Input[] inputs,int size);
        [StructLayout(LayoutKind.Sequential)]
        struct Key { public ushort vk,scan; public uint flags,time; public IntPtr info; }
        [StructLayout(LayoutKind.Sequential)]
        struct Mouse { public int x,y; public uint data,flags,time; public IntPtr info; }
        [StructLayout(LayoutKind.Explicit)]
        struct Payload { [FieldOffset(0)] public Key key; [FieldOffset(0)] public Mouse mouse; }
        [StructLayout(LayoutKind.Sequential)]
        struct Input { public uint type; public Payload data; }
        public static bool Ready(IntPtr target) {
            return target!=IntPtr.Zero && target==GetForegroundWindow() &&
                new[]{16,17,18,91,92,86}.All(k=>(GetAsyncKeyState(k)&0x8000)==0);
        }
        // Never synthesize Return, Tab or keyboard shortcuts from remote control characters.
        public static bool Type(IntPtr target,string value) {
            if(value.Length==0 || value.Any(c=>char.IsControl(c) || c=='\u2028' || c=='\u2029')) return false;
            var data=new Input[2*value.Length];
            for(int i=0;i<data.Length;i++) {
                data[i].type=1;
                data[i].data.key.scan=value[i/2];
                data[i].data.key.flags=(uint)(4 | ((i&1)*2));
            }
            return Ready(target) && SendInput((uint)data.Length,data,Marshal.SizeOf(typeof(Input)))==data.Length;
        }
    }

    internal class Desktop : Form {
        const string RunKey=@"Software\Microsoft\Windows\CurrentVersion\Run";
        static string StartupCommand { get { return "\""+Application.ExecutablePath+"\" --tray"; } }
        static bool AtLogin() {
            using(var key=Registry.CurrentUser.OpenSubKey(RunKey))
                return key!=null && string.Equals(key.GetValue("ClipNear") as string,StartupCommand,StringComparison.OrdinalIgnoreCase);
        }
        internal static void SetAtLogin(bool enabled) {
            using(var key=Registry.CurrentUser.CreateSubKey(RunKey)) {
                if(enabled) key.SetValue("ClipNear",StartupCommand);
                else if(AtLogin()) key.DeleteValue("ClipNear",false);
            }
        }
        readonly Color ink=Color.FromArgb(22,41,57), green=Color.FromArgb(0,108,94);
        readonly Label state,details,help,code,foot;
        readonly Button primary,secondary;
        readonly NotifyIcon tray;
        readonly Link link;
        bool hotkey,quitting,waiting;
        DateTime pairUntil,refreshAddressesAfter;
        string addresses;
        readonly System.Windows.Forms.Timer tick=new System.Windows.Forms.Timer { Interval=500 };
        readonly ManualResetEventSlim decision=new ManualResetEventSlim(false);
        volatile bool approved,asking;

        [STAThread] static void Main(string[] args) {
            using(var instance=new Mutex(true,@"Local\ClipNear.Desktop.1",out bool first)) {
                Application.EnableVisualStyles();
                Application.SetCompatibleTextRenderingDefault(false);
                bool atLogin=Array.IndexOf(args,"--tray")>=0;
                if(!first) {
                    if(!atLogin) MessageBox.Show("ClipNear 已运行，请在系统托盘中打开。","ClipNear");
                    return;
                }
                try {
                    string dir=Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),"ClipNear");
                    var panel=new Desktop(new Link(dir));
                    if(atLogin && panel.link.Paired) {
                        panel.FormClosed+=(s,e)=>Application.ExitThread();
                        panel.StartServices();
                        Application.Run();
                    } else Application.Run(panel);
                }
                catch(Exception e) {
                    MessageBox.Show(e is SocketException ? "无法监听 TCP 43782，请检查端口是否被占用。" :
                        "启动失败（"+e.GetType().Name+"）。请检查 .NET Framework 4.8 及本地数据目录。","ClipNear");
                }
            }
        }
        Label TextBlock(int x,int y,int w,int h,string title,int size,Color color,bool bold=false) {
            var item=new Label { Text=title,Left=x,Top=y,Width=w,Height=h,ForeColor=color,
                Font=new Font("Microsoft YaHei UI",size,bold ? FontStyle.Bold : FontStyle.Regular,GraphicsUnit.Pixel),
                TextAlign=ContentAlignment.MiddleLeft };
            Controls.Add(item); return item;
        }
        Button ActionButton(int x,int width,bool solid) {
            var b=new Button { Left=x,Top=338,Height=44,Width=width,FlatStyle=FlatStyle.Flat,
                ForeColor=solid?Color.White:ink,BackColor=solid?green:Color.White,
                Font=new Font("Microsoft YaHei UI",15,FontStyle.Bold,GraphicsUnit.Pixel),Cursor=Cursors.Hand };
            b.FlatAppearance.BorderColor=Color.FromArgb(204,219,224);
            b.FlatAppearance.BorderSize=solid?0:1;
            Controls.Add(b); return b;
        }
        static string Addresses() {
            var addresses=NetworkInterface.GetAllNetworkInterfaces()
                .Where(n=>n.OperationalStatus==OperationalStatus.Up && (n.NetworkInterfaceType==NetworkInterfaceType.Wireless80211 || n.NetworkInterfaceType==NetworkInterfaceType.Ethernet))
                .OrderByDescending(n=>n.GetIPProperties().GatewayAddresses.Count>0)
                .SelectMany(n=>n.GetIPProperties().UnicastAddresses).Select(a=>a.Address)
                .Where(a=>a.AddressFamily==AddressFamily.InterNetwork && Link.Local(a) && !System.Net.IPAddress.IsLoopback(a))
                .Select(a=>a.ToString()).Take(3);
            string result=String.Join("    ",addresses);
            return result==""?"请先连接局域网":result;
        }
        public Desktop(Link connection) {
            Text="ClipNear  ·  远程粘贴";
            FormBorderStyle=FormBorderStyle.FixedSingle; MaximizeBox=false;
            AutoScaleMode=AutoScaleMode.None; StartPosition=FormStartPosition.CenterScreen;
            ClientSize=new Size(500,448); BackColor=Color.FromArgb(246,249,250);
            Icon=Icon.ExtractAssociatedIcon(Application.ExecutablePath);
            TextBlock(28,20,280,38,"ClipNear",25,ink,true);
            state=TextBlock(287,24,185,34,"",14,green,true);
            state.TextAlign=ContentAlignment.MiddleRight;
            details=TextBlock(28,80,450,44,"",25,ink,true);
            help=TextBlock(29,132,445,74,"",15,ink);
            code=TextBlock(28,218,448,64,"",18,green,true);
            code.TextAlign=ContentAlignment.MiddleCenter; code.BackColor=Color.FromArgb(222,242,237);
            TextBlock(28,290,450,30,"只在按下快捷键时取用，不改写电脑剪贴板。",14,ink);
            primary=ActionButton(28,272,true); secondary=ActionButton(312,160,false);
            foot=TextBlock(28,391,450,42,"关闭窗口后仍在托盘运行，右键托盘图标可退出。",13,Color.FromArgb(79,99,112));
            var menu=new ContextMenu();
            menu.MenuItems.Add("打开 ClipNear",(s,e)=>ShowPanel());
            var login=menu.MenuItems.Add("登录 Windows 后自动启动");
            menu.Popup+=(s,e)=>login.Checked=AtLogin();
            login.Click+=(s,e)=>{
                try { SetAtLogin(!AtLogin()); login.Checked=AtLogin(); }
                catch(Exception ex) when(ex is UnauthorizedAccessException || ex is System.Security.SecurityException || ex is IOException) {
                    Notice("无法更改自启动，请检查当前用户的启动项权限");
                }
            };
            menu.MenuItems.Add("退出",(s,e)=>{ quitting=true; Close(); });
            tray=new NotifyIcon {Text="ClipNear",Icon=Icon,ContextMenu=menu};
            tray.DoubleClick+=(s,e)=>ShowPanel();
            link=connection;
            link.AcceptPair=()=>!quitting && (bool)Invoke(new Func<bool>(()=>waiting && DateTime.UtcNow<pairUntil && Visible));
            link.Approve=Ask; link.Changed=()=>UI(RefreshPanel);
            primary.Click+=(s,e)=>{
                if(asking) { approved=true; decision.Set(); return; }
                if(link.Paired) { Hide(); return; }
                waiting=!waiting; pairUntil=DateTime.UtcNow.AddSeconds(120); RefreshPanel();
            };
            secondary.Click+=(s,e)=>{
                if(asking) { approved=false; decision.Set(); return; }
                if(!link.Paired) { quitting=true; Close(); return; }
                if(MessageBox.Show("清除本机配对记录并断开手机？","ClipNear",MessageBoxButtons.YesNo,MessageBoxIcon.Question)==DialogResult.Yes)
                    link.Forget();
            };
            tick.Tick+=(s,e)=>{if(waiting && !asking && DateTime.UtcNow>pairUntil) {waiting=false; RefreshPanel();}};
            Shown+=(s,e)=>StartServices();
        }
        void StartServices() {
            if(tray.Visible) return;
            hotkey=KeysIn.RegisterHotKey(Handle,1,0x4003,0x56);
            if(!hotkey) { foot.ForeColor=Color.Firebrick; foot.Text="Ctrl + Alt + V 已被其他程序占用，释放后请重启 ClipNear。"; }
            link.Start(); tray.Visible=true; RefreshPanel();
            NetworkChange.NetworkAddressChanged+=NetworkChanged;
            if(!hotkey && !Visible) Notice(foot.Text);
        }
        void NetworkChanged(object sender,EventArgs args) {
            link.CheckConnection();
            UI(()=>{ addresses=null; RefreshPanel(); });
        }
        void ShowPanel() { addresses=null; Show(); WindowState=FormWindowState.Normal; Activate(); RefreshPanel(); }
        void UI(Action a) {
            try { if(!quitting && IsHandleCreated) BeginInvoke(a); } catch(InvalidOperationException) {}
        }
        bool Ask(string sas) {
            if(quitting) return false;
            var displayed=(bool)Invoke(new Func<bool>(()=>{
                if(quitting || !waiting || DateTime.UtcNow>pairUntil || !Visible) return false;
                approved=false; decision.Reset(); asking=true;
                RefreshPanel(); code.Text=sas.Substring(0,4)+"   "+sas.Substring(4,4)+"   "+sas.Substring(8);
                Activate(); return true;
            }));
            if(!displayed) return false;
            bool ok=decision.Wait(85000) && approved;
            UI(()=>{ asking=false;waiting=false;RefreshPanel(); });
            return ok;
        }
        void RefreshPanel() {
            bool online=link.Online,paired=link.Paired;
            tick.Enabled=waiting;
            tray.Text="ClipNear · "+(online?"手机已连接":"等待连接");
            if(!Visible) return;
            state.Text=online?"●  手机已连接":paired?"○  等待手机":asking?"●  正在核对":waiting?"●  等待配对":"○  尚未配对";
            details.Text=asking?"两端的配对码一致吗？":online?"在输入框里按下快捷键":paired?"等待手机自动重连":"连接你的手机";
            help.Text=asking?"请逐组对照手机上的字符。两端都确认后，即可使用远程粘贴。":
                online?"手机解锁后复制一行文字。\n在电脑上选中目标输入框，按下并松开下方快捷键。":
                paired?"确认两端在同一局域网，手机已启用远程粘贴。若电脑地址变化，可在手机上更新地址。":
                waiting?"配对窗口已开启两分钟。请在手机上输入下方电脑地址并发起配对。":"连接同一 Wi-Fi，点击下方「开始配对」，再在手机上输入这台电脑的局域网地址。";
            if(!asking) {
                if(!online && (addresses==null || DateTime.UtcNow>=refreshAddressesAfter)) {
                    addresses=Addresses();
                    refreshAddressesAfter=DateTime.UtcNow.AddSeconds(10);
                }
                code.Text=online?"Ctrl    +    Alt    +    V":addresses;
            }
            primary.Text=asking?"一致，允许配对":paired?"收起到托盘":waiting?"取消等待":"开始配对";
            secondary.Text=asking?"拒绝":paired?"解除配对":"退出";
        }
        void Notice(string message) { tray.ShowBalloonTip(2500,"ClipNear",message,ToolTipIcon.Info); }
        bool busy;
        protected override void WndProc(ref Message m) {
            base.WndProc(ref m);
            // WM_POWERBROADCAST: resume from standby or an automatic wake.
            if(m.Msg==0x0218 && (m.WParam.ToInt64()==7 || m.WParam.ToInt64()==18)) {
                if(link!=null) link.CheckConnection();
                return;
            }
            if(m.Msg!=0x0312 || busy) return;
            IntPtr target=KeysIn.GetForegroundWindow();
            if(target==IntPtr.Zero || target==Handle) { Notice("请先选中其他应用的输入框"); return; }
            IntPtr field=KeysIn.Focus();
            var age=System.Diagnostics.Stopwatch.StartNew();
            busy=link.Request((value,error)=>UI(async ()=>{
                try {
                    if(error!=null) { Notice(error); return; }
                    while(age.ElapsedMilliseconds<2200 && KeysIn.GetForegroundWindow()==target && !KeysIn.Ready(target))
                        await System.Threading.Tasks.Task.Delay(25);
                    if(age.ElapsedMilliseconds>4000 || !KeysIn.Ready(target) || KeysIn.Focus()!=field) { Notice("已取消，请保持输入焦点不变并松开快捷键"); return; }
                    if(!KeysIn.Type(target,value)) Notice("未能输入，请使用普通权限的输入框和单行文字");
                } finally { busy=false; }
            }));
            if(!busy) Notice("手机未连接，请检查两端状态");
        }
        protected override void OnFormClosing(FormClosingEventArgs e) {
            if(e.CloseReason==CloseReason.UserClosing && !quitting) {
                waiting=false; if(asking) { approved=false; decision.Set(); }
                Hide(); e.Cancel=true; return;
            }
            quitting=true; decision.Set(); tick.Stop();
            NetworkChange.NetworkAddressChanged-=NetworkChanged;
            link.Dispose();
            if(hotkey) KeysIn.UnregisterHotKey(Handle,1);
            tray.ContextMenu.Dispose(); tray.Dispose(); base.OnFormClosing(e);
        }
    }
}
