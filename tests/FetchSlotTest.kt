package app.clipnear

import java.io.IOException
import java.net.Socket

fun main() {
    val slot=FetchSlot()
    check(!slot.busy)
    val first=checkNotNull(slot.begin(0))
    check(slot.busy)
    val socket=Socket()
    slot.attach(first,socket)
    check(slot.begin(20)==null)
    check(slot.cancel() && socket.isClosed)
    check(!slot.busy && !slot.current(first,1000))
    val second=checkNotNull(slot.begin(1000))
    check(!slot.cancel(first) && slot.current(second,1100))
    Socket().use { raw ->
        check(runCatching { slot.attach(first,raw) }.exceptionOrNull() is IOException)
        slot.attach(second,raw)
        check(slot.current(second,6999) && !slot.current(second,7000))
        val next=checkNotNull(slot.begin(7000))
        check(raw.isClosed && !slot.cancel(second) && slot.busy)
        check(slot.current(next,7100) && slot.cancel(next))
        check(!slot.cancel(next) && !slot.busy)
    }
    println("PASS lock, deadline, duplicate taps, socket closure and stale callback isolation")
}