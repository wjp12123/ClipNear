package app.clipnear

// Owned by the link thread. A wake after a failure should not inherit a long backoff.
class RetryPlan {
    private var failures=0
    private var asleep=false
    val discover get() = if(asleep && failures>7) failures%6==1 else failures%3==1

    fun failed(screenOff:Boolean=false,knownUsb:Boolean=false): Long {
        asleep=screenOff
        val cap=when {
            knownUsb && screenOff -> 15L
            knownUsb -> 5L
            screenOff -> 120L
            else -> 30L
        }
        val seconds=(1L shl failures.coerceAtMost(7)).coerceAtMost(cap)
        failures++
        return seconds
    }
    fun connected() { failures=0 }
    fun wake() { if (failures>0) failures=1 }
}

// Try the newest protocol twice before falling back on a pinned peer closing the handshake.
// Never inherit a downgrade across established sessions.
class SessionPlan {
    // Once this desktop has answered a v7 hello, tolerate two more transient closes.
    private val modes=intArrayOf(7,7,7,7,6,5,2)
    private var index=2
    val kind get()=modes[index]
    fun rejected():Boolean {
        if(index==modes.lastIndex) return false
        index++
        return true
    }
    fun connected() { index=if(kind==7) 0 else 2 }
}

fun permissionLabel(code:Int) = when(code) {
    10 -> "电脑尚未授权"
    11 -> "电脑已临时授权"
    12 -> "电脑已长期授权"
    else -> "旧版电脑未报告授权状态"
}
fun shouldProbe(modern:Boolean,elapsed:Long,force:Boolean)=modern && (force || elapsed>=10000)

fun heartbeat(kind:Int,interactive:Boolean) = if(kind>=6 && !interactive) 9 else 0
fun idleLimit(response:Int) = if(response==9) 75000 else 45000

fun linkIssue(error:Exception) = when(error) {
    is java.net.SocketTimeoutException -> "电脑响应超时"
    is java.net.NoRouteToHostException -> "电脑地址不可达"
    is java.net.ConnectException -> "未能连接电脑端"
    is javax.net.ssl.SSLHandshakeException -> "无法验证电脑连接"
    else -> "连接中断"
}
