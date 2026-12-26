package app.clipnear

import java.io.IOException
import java.net.Socket

// A late callback must never complete or cancel a newer transfer.
class FetchSlot {
    class Request(val deadline:Long)
    @Volatile private var active:Request?=null
    private var socket:Socket?=null
    val busy get()=active!=null

    @Synchronized fun begin(now:Long,timeout:Long=TIMEOUT):Request? {
        active?.let {
            if (now<it.deadline) return null
            cancel(it)
        }
        return Request(now+timeout).also { active=it }
    }
    fun current(request:Request,now:Long)=active===request && now<request.deadline

    @Synchronized fun attach(request:Request,raw:Socket) {
        if (active!==request) throw IOException("Cancelled")
        socket=raw
    }
    @Synchronized fun cancel(request:Request?=active):Boolean {
        if (request==null || request!==active) return false
        active=null
        try { socket?.close() } catch (_:IOException) {}
        socket=null
        return true
    }
    companion object { const val TIMEOUT=6000L }
}