package app.clipnear

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.net.*
import android.os.*
import android.provider.Settings
import java.io.*
import java.net.*
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

class Boot : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        if (intent.action !in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) return
        if (c.enabled && Settings.canDrawOverlays(c)) Remote.start(c)
    }
}

class Remote : Service() {
    companion object {
        const val STATE = "app.clipnear.STATE"
        private const val CHANNEL = "link"
        private enum class Phase { STOPPED, CONNECTING, NETWORK, RETRYING, ONLINE, INVALID }
        private var phase=Phase.STOPPED
        val online get() = phase==Phase.ONLINE
        val invalid get() = phase==Phase.INVALID
        val needsNetwork get() = phase==Phase.NETWORK
        val retrying get() = phase==Phase.RETRYING
        var computer="Windows"
            private set
        private const val RETRY = "app.clipnear.RETRY"
        private const val STOP = "app.clipnear.STOP"
        // Only accessed on the main thread by the activity, tile and service lifecycle.
        private var active: Remote? = null
        fun fetch(ctx: Context) {
            val service=active
            if (service==null || !ctx.enabled || !online) {
                ctx.feedback("请先启用 ClipNear 并连接电脑")
                return
            }
            service.fetchText()
        }
        @Volatile var status = "未运行"
        fun start(ctx: Context, retry: Boolean = false) {
            val intent=Intent(ctx,Remote::class.java)
            if (retry) intent.action=RETRY
            try { ctx.startForegroundService(intent) }
            catch (_: RuntimeException) {
                if (!online) {
                    phase=Phase.STOPPED
                    status="系统拒绝启动，请打开应用重试"
                }
            }
        }
    }
    private val fetches=FetchSlot()
    private fun fetchText() {
        if (!unlocked()) return feedback("请先解锁手机")
        val primary=current ?: return feedback("请先连接电脑")
        val net=currentNet ?: return feedback("请先连接电脑")
        val ip=primary.inetAddress?.hostAddress ?: return feedback("连接已断开")
        val request=fetches.begin(SystemClock.elapsedRealtime()) ?: return feedback("正在取电脑文字")
        val handler=Handler(mainLooper)
        val timeout=Runnable {
            if(fetches.cancel(request) && live && unlocked()) feedback("取文超时，请重试")
        }
        handler.postDelayed(timeout,FetchSlot.TIMEOUT)
        fun allowed() = live && enabled && current===primary && !primary.isClosed &&
            currentNet==net && cm.activeNetwork==net && unlocked() &&
            fetches.current(request,SystemClock.elapsedRealtime())
        Thread({
            val result=runCatching {
                if (!allowed()) throw IOException()
                val creds=credentials()
                try {
                    connect(ip,creds.copyOfRange(0,32),net) { fetches.attach(request,it) }.use { socket ->
                        if (!allowed()) throw IOException()
                        socket.soTimeout=4000
                        val out=socket.outputStream
                        out.write(3)
                        out.write(creds,32,32)
                        readDesktop(java.io.DataInputStream(socket.inputStream))
                    }
                } finally { creds.fill(0) }
            }
            handler.post {
                handler.removeCallbacks(timeout)
                val valid=allowed()
                if (!fetches.cancel(request) || !live) return@post
                if (!valid) return@post feedback("取文已取消，请保持解锁和连接后重试")
                result.fold({ copyDesktop(it) }, {
                    feedback((it as? DesktopDenied)?.message ?: "取文失败，请检查连接和电脑端版本")
                })
            }
        },"clipnear-fetch").start()
    }
    private val wake = Semaphore(0)
    private val cm by lazy { getSystemService(ConnectivityManager::class.java)!! }
    @Volatile private var live = true
    @Volatile private var current: Socket? = null
    @Volatile private var currentNet: Network? = null
    private val power by lazy { getSystemService(PowerManager::class.java)!! }
    @Volatile private var idleTimeout = idleLimit(0)
    @Volatile private var lastReceived = 0L
    private var worker: Thread? = null
    private val callback = object : ConnectivityManager.NetworkCallback() {
        private var lastNetwork: Network? = null
        private var addresses = emptySet<Pair<InetAddress,Int>>()
        override fun onAvailable(network: Network) {
            if (network != currentNet) reconnect()
            else if (current == null) wake.release()
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (currentNet==null && usable(caps)) wake.release()
        }
        override fun onLost(network: Network) {
            if (network == currentNet) reconnect()
        }
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            val ipv4 = properties.linkAddresses.filter { it.address is Inet4Address }
                .map { it.address to it.prefixLength }.toSet()
            if (lastNetwork == network && currentNet == network && addresses != ipv4) reconnect()
            else if (lastNetwork != network && current == null) wake.release()
            lastNetwork = network
            addresses = ipv4
        }
    }
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action==Intent.ACTION_SCREEN_OFF) {
                fetches.cancel()
                return
            }
            if (!live || !enabled) return
            checkConnection()
        }
    }
    private fun checkConnection() {
        val last = lastReceived
        if (current == null) wake.release()
        else if (last != 0L && SystemClock.elapsedRealtime() - last > idleTimeout) reconnect()
    }
    private fun reconnect() {
        fetches.cancel()
        try { current?.close() } catch (_: IOException) {}
        wake.release()
    }
    override fun onBind(intent: Intent?) = null
    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this,0,Intent(this,Main::class.java),PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this,1,Intent(this,Remote::class.java).setAction(STOP),PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.notice)
            .setContentTitle("ClipNear  ·  " + text).setContentText("双向按需取文 · 仅限配对设备")
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?,"暂停",stop).build()).build()
    }
    private fun update(text:String,next:Phase=Phase.RETRYING,name:String="Windows") {
        Handler(mainLooper).post {
            if (live && (status!=text || phase!=next || computer!=name)) {
                phase=next
                computer=name
                status = text
                getSystemService(NotificationManager::class.java)!!.notify(1,notification(text))
                sendBroadcast(Intent(STATE).setPackage(packageName))
            }
        }
    }
    override fun onCreate() {
        super.onCreate()
        active=this
        val nm = getSystemService(NotificationManager::class.java)!!
        nm.createNotificationChannel(NotificationChannel(CHANNEL,"远程粘贴",NotificationManager.IMPORTANCE_LOW))
        phase=Phase.CONNECTING
        status = "准备连接"
        startForeground(1,notification(status),ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        cm.registerDefaultNetworkCallback(callback)
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screen,filter,RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(screen,filter)
    }
    override fun onStartCommand(intent: Intent?, flags: Int,startId: Int): Int {
        if (intent?.action == STOP) prefs.edit().putBoolean("enabled",false).apply()
        if (!enabled || !Settings.canDrawOverlays(this)) { stopSelf(); return START_NOT_STICKY }
        if (worker?.isAlive != true) {
            worker=Thread({ runLink() },"clipnear-link").apply { start() }
        } else if (intent?.action==RETRY && lastReceived==0L) {
            reconnect()
        } else checkConnection()
        return START_STICKY
    }
    override fun onDestroy() {
        active=null
        live=false
        unregisterReceiver(screen)
        cm.unregisterNetworkCallback(callback)
        reconnect()
        phase=Phase.STOPPED
        computer="Windows"
        status="未运行"
        sendBroadcast(Intent(STATE).setPackage(packageName))
        super.onDestroy()
    }

    private fun usable(caps:NetworkCapabilities) = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)

    private fun runLink() {
        val creds=try { credentials() } catch (_: Exception) { update("配对信息失效，请解除后重试",Phase.INVALID); return }
        val pin=creds.copyOfRange(0,32)
        val retry=RetryPlan()
        var mode=6
        while (live && enabled) {
            if (wake.drainPermits()>0) retry.wake()
            val net=cm.activeNetwork
            val caps=net?.let { cm.getNetworkCapabilities(it) }
            if (net==null || caps==null || !usable(caps)) {
                currentNet=null
                update("等待 Wi-Fi 或有线网络",Phase.NETWORK)
                retry.wake()
                if (live) wake.tryAcquire(15,TimeUnit.MINUTES)
                continue
            }
            if (currentNet!=net) retry.wake()
            currentNet=net
            val saved=prefs.getString("ip","")!!
            val hosts=linkedSetOf<String>()
            // Try newly discovered addresses first after a failed direct connection.
            if (retry.discover) {
                try {
                    val broadcast=cm.getLinkProperties(net)?.interfaceName?.let { NetworkInterface.getByName(it) }
                        ?.interfaceAddresses?.firstNotNullOfOrNull { it.broadcast } ?: InetAddress.getByName("255.255.255.255")
                    hosts.addAll(findComputer(net,broadcast))
                } catch (_: Exception) {}
            }
            hosts.add(saved)
            var issue="连接中断"
            for (ip in hosts) {
                if (!live || !enabled || cm.activeNetwork!=net) break
                var established=false
                try {
                    connect(ip,pin,net) {
                        current=it
                        if (!live || !enabled || cm.activeNetwork!=net) throw IOException()
                    }.use { socket ->
                        val input=socket.inputStream
                        val out=socket.outputStream
                        // Older desktops close unknown sessions. Retry their original handshake.
                        val kind=mode
                        val useName=kind>=5
                        mode=if(kind==6) 5 else 2
                        out.write(kind)
                        out.write(creds,32,32)
                        if(useName){
                            val model=deviceLabel(Build.MODEL,"Android").encodeToByteArray()
                            out.write(model.size)
                            out.write(model)
                        }
                        if (input.read()!=5) throw IOException()
                        val pc=if(useName){
                            val size=input.read()
                            if(size !in 1..80) throw IOException()
                            val bytes=ByteArray(size)
                            DataInputStream(input).readFully(bytes)
                            mode=kind
                            deviceLabel(bytes.decodeToString(),"Windows")
                        }else "Windows"
                        established=true
                        if (ip!=saved && live && enabled) prefs.edit().putString("ip",ip).apply()
                        idleTimeout=idleLimit(0)
                        socket.soTimeout=idleTimeout
                        lastReceived=SystemClock.elapsedRealtime()
                        retry.connected()
                        update("电脑已连接",Phase.ONLINE,pc)
                        while (live && enabled) {
                            val command=input.read()
                            val response=if(command==0) heartbeat(kind,power.isInteractive) else 0
                            if (idleTimeout!=idleLimit(response)) {
                                idleTimeout=idleLimit(response)
                                socket.soTimeout=idleTimeout
                            }
                            lastReceived=SystemClock.elapsedRealtime()
                            when (command) {
                                0 -> out.write(response)
                                1 -> {
                                    val reply=readOnce { live && enabled && current?.isClosed==false }
                                    try {
                                        if (!live || !enabled) return
                                        out.write(reply)
                                    } finally { reply.fill(0) }
                                }
                                else -> throw IOException()
                            }
                        }
                    }
                } catch (e: Exception) {
                    issue=linkIssue(e)
                } finally {
                    lastReceived=0L
                    current=null
                    fetches.cancel()
                }
                if (established || wake.availablePermits()>0) break
            }
            if (live && enabled) {
                val delay=retry.failed(!power.isInteractive)
                update("$issue，${delay} 秒后重试")
                if (wake.tryAcquire(delay, TimeUnit.SECONDS)) retry.wake()
            }
        }
        creds.fill(0)
    }
}
