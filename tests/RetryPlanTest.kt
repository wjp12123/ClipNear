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
    println("PASS retry intervals, discovery, wake and reset")
}
