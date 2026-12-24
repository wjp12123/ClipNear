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
        var permission=0
            private set
        private var version=""
        fun diagnostics():String {
            val r=active ?: return "服务未运行"
            val now=SystemClock.elapsedRealtime()
            val uptime=if(online) (now-r.since)/1000 else 0
            val transfer=if(r.transfer==0L) "暂无" else "${r.direction} · ${(now-r.transfer)/1000} 秒前"
            return "$status\nWindows ${version.ifEmpty { "未知" }}\n在线 ${uptime/60} 分 ${uptime%60} 秒 · 已重连 ${r.reconnects} 次\n最近传输  $transfer\n最近断线  ${r.lastIssue}\n\n仅统计本次服务运行，不保存文字。"
        }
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
            if(permission==10) return ctx.feedback("请先在电脑允许手机取文")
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
    private var since=0L
    private var reconnects=0
    private var lastIssue="暂无"
    private var transfer=0L
    private var direction=""
    private fun transferred(way:String) {
        transfer=SystemClock.elapsedRealtime()
        direction=way
    }
    private var probing:Socket?=null
    private fun fetchText() {
        if (!unlocked()) return feedback("请先解锁手机")
        val primary=current ?: return feedback("请先连接电脑")
        val net=currentNet ?: return feedback("请先连接电脑")
        val ip=primary.inetAddress?.hostAddress ?: return feedback("连接已断开")
        val request=fetches.begin(SystemClock.elapsedRealtime()) ?: return feedback("正在取电脑文字")
        val handler=Handler(mainLooper)
        val timeout=Runnable {
            if(fetches.cancel(request) && live && unlocked()) {
                feedback("取文超时，请重试")
                checkConnection(true)
            }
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
                result.fold({ if(copyDesktop(it)) transferred("电脑 → 手机") }, {
                    if(it !is DesktopDenied) checkConnection(true)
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
    private fun checkConnection(force:Boolean=false) {
        val primary=current ?: return wake.release()
        val last=lastReceived
        if(last==0L) return
        val elapsed=SystemClock.elapsedRealtime()-last
        if(elapsed>idleTimeout) return reconnect()
        if(!shouldProbe(version.isNotEmpty(),elapsed,force) || probing!=null) return
        val net=currentNet ?: return
        val ip=primary.inetAddress?.hostAddress ?: return
        probing=primary
        // An acknowledgement on a new socket alone cannot prove the old one still works.
        Handler(mainLooper).postDelayed({
            if(probing===primary) probing=null
            if(live && enabled && current===primary && lastReceived==last) {
                try { primary.close() } catch (_:IOException) {}
                wake.release()
            }
        },5000)
        Thread({
            runCatching {
                val creds=credentials()
                try {
                    connect(ip,creds.copyOfRange(0,32),net) {
                        if(!live || current!==primary) throw IOException()
                    }.use { socket ->
                        if(current!==primary || !live || !enabled) return@use
                        socket.soTimeout=3000
                        socket.outputStream.write(8)
                        socket.outputStream.write(creds,32,32)
                        socket.inputStream.read()
                    }
                } finally { creds.fill(0) }
            }
        },"clipnear-probe").start()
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
    private fun update(text:String,next:Phase=Phase.RETRYING,name:String="Windows",pcVersion:String="",grant:Int=0) {
        Handler(mainLooper).post {
            if (live && (status!=text || phase!=next || computer!=name || permission!=grant || version!=pcVersion)) {
                if(next==Phase.ONLINE && phase!=Phase.ONLINE) {
                    if(since!=0L) reconnects++
                    since=SystemClock.elapsedRealtime()
                }
                if(next!=Phase.ONLINE && phase==Phase.ONLINE) lastIssue=text.substringBefore("，")
                permission=grant
                version=pcVersion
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
        permission=0
        version=""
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
        val sessions=SessionPlan()
        var hostsToRetry:String?=null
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
            val next=hostsToRetry
            hostsToRetry=null
            if(next!=null) hosts.add(next)
            else if (retry.discover) {
                try {
                    val broadcast=cm.getLinkProperties(net)?.interfaceName?.let { NetworkInterface.getByName(it) }
                        ?.interfaceAddresses?.firstNotNullOfOrNull { it.broadcast } ?: InetAddress.getByName("255.255.255.255")
                    hosts.addAll(findComputer(net,broadcast))
                } catch (_: Exception) {}
            }
            hosts.add(saved)
            var negotiate=false
            var issue="连接中断"
            for (ip in hosts) {
                if (!live || !enabled || cm.activeNetwork!=net) break
                var established=false
                var awaitingHello=false
                try {
                    connect(ip,pin,net) {
                        current=it
                        if (!live || !enabled || cm.activeNetwork!=net) throw IOException()
                    }.use { socket ->
                        val input=socket.inputStream
                        val out=socket.outputStream
                        // Older desktops close unknown sessions. Retry their original handshake.
                        val kind=sessions.kind
                        val useName=kind>=5
                        awaitingHello=true
                        out.write(kind)
                        out.write(creds,32,32)
                        if(useName){
                            val model=deviceLabel(Build.MODEL,"Android").encodeToByteArray()
                            out.write(model.size)
                            out.write(model)
                        }
                        if(kind==7){
                            val appVersion=packageManager.getPackageInfo(packageName,0).versionName!!.encodeToByteArray()
                            out.write(appVersion.size)
                            out.write(appVersion)
                        }
                        if (input.read()!=5) throw EOFException()
                        awaitingHello=false
                        val pc=if(useName){
                            val size=input.read()
                            if(size !in 1..80) throw IOException()
                            val bytes=ByteArray(size)
                            DataInputStream(input).readFully(bytes)
                            deviceLabel(bytes.decodeToString(),"Windows")
                        }else "Windows"
                        val pcVersion=if(kind==7) {
                            val size=input.read()
                            if(size !in 1..32) throw IOException()
                            val bytes=ByteArray(size)
                            DataInputStream(input).readFully(bytes)
                            bytes.decodeToString().also { if(!it.matches(Regex("[A-Za-z0-9.-]+"))) throw IOException() }
                        }else ""
                        var grant=if(kind==7) input.read().also { if(it !in 10..12) throw IOException() } else 0
                        sessions.connected()
                        established=true
                        if (ip!=saved && live && enabled) prefs.edit().putString("ip",ip).apply()
                        idleTimeout=idleLimit(0)
                        socket.soTimeout=idleTimeout
                        lastReceived=SystemClock.elapsedRealtime()
                        retry.connected()
                        update("电脑已连接",Phase.ONLINE,pc,pcVersion,grant)
                        while (live && enabled) {
                            val command=input.read()
                            if(command<0) throw EOFException()
                            val statusFrame=kind==7 && command in 10..12
                            val response=if(command==0 || statusFrame) heartbeat(kind,power.isInteractive) else 0
                            if (idleTimeout!=idleLimit(response)) {
                                idleTimeout=idleLimit(response)
                                socket.soTimeout=idleTimeout
                            }
                            lastReceived=SystemClock.elapsedRealtime()
                            when (command) {
                                in 10..12 -> {
                                    if(!statusFrame) throw IOException()
                                    out.write(response)
                                    if(grant!=command) {
                                        grant=command
                                        update("电脑已连接",Phase.ONLINE,pc,pcVersion,grant)
                                    }
                                }
                                0 -> out.write(response)
                                1 -> {
                                    val reply=readOnce { live && enabled && current?.isClosed==false }
                                    try {
                                        if (!live || !enabled) return
                                        out.write(reply)
                                        if(reply[0].toInt()==1) Handler(mainLooper).post { if(live) transferred("手机 → 电脑") }
                                    } finally { reply.fill(0) }
                                }
                                else -> throw IOException()
                            }
                        }
                    }
                } catch (e: Exception) {
                    if(awaitingHello && e is IOException && e !is java.io.InterruptedIOException &&
                        wake.availablePermits()==0 && cm.activeNetwork==net && sessions.rejected()) {
                        // Retry compatibility handshakes only with this certificate-pinned peer.
                        if(ip!=saved) hostsToRetry=ip
                        negotiate=true
                    }
                    issue=linkIssue(e)
                } finally {
                    lastReceived=0L
                    current=null
                    fetches.cancel()
                }
                if (established || negotiate || wake.availablePermits()>0) break
            }
            if (live && enabled) {
                if(negotiate) {
                    wake.tryAcquire(300,TimeUnit.MILLISECONDS)
                    continue
                }
                val delay=retry.failed(!power.isInteractive)
                update("$issue，${delay} 秒后重试")
                if (wake.tryAcquire(delay, TimeUnit.SECONDS)) retry.wake()
            }
        }
        creds.fill(0)
    }
}
