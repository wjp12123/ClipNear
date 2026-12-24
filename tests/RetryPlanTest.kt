package app.clipnear

fun main() {
    val plan=RetryPlan()
    plan.wake()
    check(!plan.discover)
    val delays=(1..9).map { attempt ->
        val delay=plan.failed()
        check(plan.discover == (attempt in listOf(1,4,7)))
        delay
    }
    check(delays==listOf(1L,2L,4L,8L,16L,30L,30L,30L,30L))
    plan.wake()
    check(plan.discover)
    check(plan.failed()==2L)
    plan.connected()
    check(!plan.discover)
    check(plan.failed()==1L)
    plan.connected()
    check((1..9).map { plan.failed(true) }==listOf(1L,2L,4L,8L,16L,32L,64L,120L,120L))
    check(plan.failed(false)==30L)
    plan.wake()
    check(plan.discover && plan.failed()==2L)
    for (kind in listOf(2,5,6)) {
        check(heartbeat(kind,true)==0)
        check(heartbeat(kind,false)==if(kind==6) 9 else 0)
    }
    check(idleLimit(0)==45000 && idleLimit(9)==75000)
    check(linkIssue(java.net.SocketTimeoutException())=="电脑响应超时")
    check(linkIssue(java.net.ConnectException())=="未能连接电脑端")
    check(linkIssue(javax.net.ssl.SSLHandshakeException(""))=="无法验证电脑连接")
    check(linkIssue(java.net.NoRouteToHostException())=="电脑地址不可达")
    check(linkIssue(java.io.IOException())=="连接中断")
    println("PASS retry, discovery, wake, screen-off, legacy heartbeat and diagnostics")
}
