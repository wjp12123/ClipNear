package app.clipnear

fun main() {
    val routes=RoutePlan()
    check(routes.canSwitch(1,true,false))
    check(!routes.canSwitch(1,false,false) && !routes.canSwitch(1,true,true))
    routes.usbLost(5000)
    check(routes.preferLan(64999) && !routes.canSwitch(64999,true,false))
    check(!routes.preferLan(65000) && routes.canSwitch(65000,true,false))
    val unstable=RetryPlan()
    repeat(50) { i ->
        val now=i*1000L
        unstable.connected(now)
        unstable.disconnected(now+500)
        val delay=unstable.failed(true,true)
        if(i>=10) check(delay==120L)
    }
    unstable.connected(100000)
    unstable.disconnected(130000)
    check(unstable.failed(true,true)==1L)
    val week=7L*24*3600*1000
    check(!expired(week,idleLimit(9,9)) && shouldProbe(true,week,false,true))
    check(!routes.canSwitch(week,false,false) && routes.canSwitch(week,true,false))
    // 7 virtual days of an absent desktop. No tight retry loop and a wake
    // must not inherit the final two-minute delay.
    val offline=RetryPlan()
    var elapsed=0L
    var attempts=0
    while(elapsed<week) {
        val pause=offline.failed(true,true)
        check(pause in 1L..120L)
        elapsed+=pause*1000L
        attempts++
    }
    check(attempts in 5040..5050)
    offline.wake()
    check(offline.discover && offline.failed(false,true)==2L)
    val missing=RetryPlan()
    check(List(5){missing.networkWait(false)}==listOf(3L,10L,30L,900L,900L))
    check(missing.networkWait(true)==3L)
    missing.networkFound()
    check(missing.networkWait(false)==3L)
    val usbSession=SessionPlan()
    check(usbSession.start(false)==7)
    check(usbSession.start(true)==9)
    check(usbSession.rejected() && usbSession.start(true)==7)
    usbSession.connected()
    check(usbSession.start(true)==9)
    check(idleLimit(9,9)==0 && idleLimit(0,9)==45000)
    check(idleLimit(9,7)==75000)
    check(heartbeat(9,false)==9 && heartbeat(9,true)==0)
    check(!expired(900000L,0) && expired(46000L,45000))
    check(shouldProbe(true,100,false,true))
    check(!shouldProbe(false,100,false,true))
    val session=SessionPlan()
    for (expected in listOf(7,7,6,5,2,2)) {
        check(session.kind==expected)
        check(session.rejected()==(expected!=2))
    }
    session.connected()
    check(session.kind==7)
    session.rejected()
    check(session.kind==7)
    session.connected()
    repeat(3) {
        check(session.rejected())
        check(session.kind==7)
    }
    check(session.rejected() && session.kind==6)
    check(shouldProbe(true,10000,false) && !shouldProbe(true,9999,false))
    check(shouldProbe(true,0,true) && !shouldProbe(false,90000,true))
    check((10..15).map(::permissionLabel).distinct().size==6)
    check(permissionLabel(13).contains("一次") && permissionLabel(14).contains("仅限文字"))
    check(permissionLabel(15).contains("退出"))
    check(diagnosticHint("USB 未发现电脑").contains("USB") && diagnosticHint("未能连接电脑端").contains("43782"))
    check(routes.cooldown(64999)==1L && routes.cooldown(65001)==0L)
    val usb=RetryPlan()
    check((1..9).map { usb.failed(false,true) }==listOf(1L,2L,4L,5L,5L,5L,5L,5L,5L))
    check(usb.failed(true,true)==15L)
    check(usb.failed(true,false)==120L)
    usb.wake()
    check(usb.discover && usb.failed(true,true)==2L)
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
    plan.connected(1000)
    plan.disconnected(31000)
    check(!plan.discover)
    check(plan.failed()==1L)
    plan.connected(1000)
    plan.disconnected(31000)
    check((1..9).map { plan.failed(true) }==listOf(1L,2L,4L,8L,16L,32L,64L,120L,120L))
    check(plan.failed(true)==120L && !plan.discover)
    repeat(3){plan.failed(true)}
    check(plan.discover)
    check(plan.failed(false)==30L)
    plan.wake()
    check(plan.discover && plan.failed()==2L)
    for (kind in listOf(2,5,6,7)) {
        check(heartbeat(kind,true)==0)
        check(heartbeat(kind,false)==if(kind>=6) 9 else 0)
    }
    check(idleLimit(0)==45000 && idleLimit(9)==75000)
    check(linkIssue(java.net.SocketTimeoutException())=="电脑响应超时")
    check(linkIssue(java.net.ConnectException())=="未能连接电脑端")
    check(linkIssue(javax.net.ssl.SSLHandshakeException(""))=="无法验证电脑连接")
    check(linkIssue(java.net.NoRouteToHostException())=="电脑地址不可达")
    check(linkIssue(java.io.IOException())=="连接中断")
    println("PASS retry, discovery, wake, screen-off, legacy heartbeat and diagnostics")
}
