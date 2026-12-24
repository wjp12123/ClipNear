package app.clipnear

// Owned by the link thread. A wake after a failure should not inherit a long backoff.
class RetryPlan {
    private var failures=0
    val discover get() = failures%3==1

    fun failed(screenOff:Boolean=false): Long {
        val seconds=(1L shl failures.coerceAtMost(7)).coerceAtMost(if(screenOff) 120L else 30L)
        failures++
        return seconds
    }
    fun connected() { failures=0 }
    fun wake() { if (failures>0) failures=1 }
}

// Only a mode 6 peer understands the longer idle interval.
fun heartbeat(kind:Int,interactive:Boolean) = if(kind==6 && !interactive) 9 else 0
fun idleLimit(response:Int) = if(response==9) 75000 else 45000

fun linkIssue(error:Exception) = when(error) {
    is java.net.SocketTimeoutException -> "电脑响应超时"
    is java.net.NoRouteToHostException -> "电脑地址不可达"
    is java.net.ConnectException -> "未能连接电脑端"
    is javax.net.ssl.SSLHandshakeException -> "无法验证电脑连接"
    else -> "连接中断"
}
