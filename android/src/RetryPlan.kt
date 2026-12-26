package app.clipnear

// Owned by the link thread. A wake after a failure should not inherit a long backoff.
class RetryPlan {
    private var missing=0
    fun networkWait(reset:Boolean):Long {
        if(reset) missing=0
        return when(missing++) { 0->3L; 1->10L; 2->30L; else->900L }
    }
    fun networkFound() { missing=0 }
    private var failures=0
    private var asleep=false
    val discover get() = if(asleep && failures>7) failures%6==1 else failures%3==1

    fun failed(screenOff:Boolean=false,knownUsb:Boolean=false): Long {
        asleep=screenOff
        val cap=when {
            screenOff && failures>=10 -> 120L
            knownUsb && screenOff -> 15L
            knownUsb -> 5L
            screenOff -> 120L
            else -> 30L
        }
        val seconds=(1L shl failures.coerceAtMost(7)).coerceAtMost(cap)
        failures++
        return seconds
    }
    // A successful hello followed by an immediate EOF must not defeat backoff.
    private var opened=0L
    fun connected(now:Long) { opened=now }
    fun disconnected(now:Long) {
        if(now-opened>=30000L) { failures=0; asleep=false }
    }
    fun wake() { if (failures>0) failures=1 }
}

// Timestamps use elapsedRealtime, including device sleep. A cooldown changes order,
// never eligibility: a working USB route can still rescue a failed LAN.
class RoutePlan {
    @Volatile private var avoidUntil=0L
    fun usbLost(now:Long) { avoidUntil=now+60000L }
    fun cooldown(now:Long)=(avoidUntil-now).coerceAtLeast(0)
    fun preferLan(now:Long)=cooldown(now)>0
    fun canSwitch(now:Long,awake:Boolean,busy:Boolean)=awake && !busy && !preferLan(now)
}

// Try the newest protocol twice before falling back on a pinned peer closing the handshake.
// Never inherit a downgrade across established sessions.
class SessionPlan {
    // Once this desktop has answered a v7 hello, tolerate two more transient closes.
    private val modes=intArrayOf(7,7,7,7,6,5,2)
    private var index=2
    private var tryUsb=true
    private var usbHello=false
    val kind get()=modes[index]
    fun start(usb:Boolean):Int {
        usbHello=usb && tryUsb
        return if(usbHello) 9 else kind
    }
    fun rejected():Boolean {
        if(usbHello) {
            usbHello=false
            tryUsb=false
            return true
        }
        if(index==modes.lastIndex) return false
        index++
        return true
    }
    fun connected() {
        index=if(usbHello || kind==7) 0 else 2
        tryUsb=true
        usbHello=false
    }
}

fun permissionLabel(code:Int) = when(code) {
    10 -> "电脑尚未授权"
    11 -> "电脑已临时授权"
    12 -> "电脑已长期授权"
    13 -> "仅允许取一次，请求失败也会用掉授权"
    14 -> "旧授权仅限文字，需图片请在电脑关闭后重新授权"
    15 -> "允许读取文字和图片，直到电脑程序退出"
    else -> "旧版电脑未报告授权状态"
}
fun diagnosticHint(issue:String)=when(issue){
    "无法验证电脑连接" -> "先核对配对电脑，不要向陌生地址重复尝试"
    "电脑地址不可达" -> "确认两端网络，检查 VPN 或访客网络隔离"
    "未能连接电脑端" -> "检查电脑端是否运行及防火墙是否允许 TCP 43782"
    "USB 未发现电脑" -> "检查 USB 共享网卡，可手动输入电脑的 USB 地址"
    "电脑响应超时" -> "请唤醒电脑，确认共享未关闭"
    else -> "检查电脑端是否运行以及两端网络是否互通"
}
fun shouldProbe(modern:Boolean,elapsed:Long,force:Boolean,sleeping:Boolean=false)=modern && (sleeping || force || elapsed>=10000)

fun heartbeat(kind:Int,interactive:Boolean) = if(kind>=6 && !interactive) 9 else 0
// Socket timeout 0 waits for a command or disconnect until the phone wakes.
fun idleLimit(response:Int,kind:Int=7) = when {
    response!=9 -> 45000
    kind==9 -> 0
    else -> 75000
}
fun expired(elapsed:Long,limit:Int)=limit!=0 && elapsed>limit

fun linkIssue(error:Exception) = when(error) {
    is java.net.SocketTimeoutException -> "电脑响应超时"
    is java.net.NoRouteToHostException -> "电脑地址不可达"
    is java.net.ConnectException -> "未能连接电脑端"
    is javax.net.ssl.SSLHandshakeException -> "无法验证电脑连接"
    else -> "连接中断"
}
