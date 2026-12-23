package app.clipnear

// Owned by the link thread. A wake after a failure should not inherit a long backoff.
class RetryPlan {
    private var failures=0
    val discover get() = failures%3==1

    fun failed(): Long {
        val seconds=(1L shl failures.coerceAtMost(5)).coerceAtMost(30)
        failures++
        return seconds
    }
    fun connected() { failures=0 }
    fun wake() { if (failures>0) failures=1 }
}
