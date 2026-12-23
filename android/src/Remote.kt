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
        const val CONNECTED = "电脑已连接"
        private const val RETRY = "app.clipnear.RETRY"
        private const val STOP = "app.clipnear.STOP"
        @Volatile var status = "未运行"
        fun start(ctx: Context, retry: Boolean = false) {
            val intent=Intent(ctx,Remote::class.java)
            if (retry) intent.action=RETRY
            try { ctx.startForegroundService(intent) }
            catch (_: RuntimeException) { status = "系统拒绝启动，请打开应用重试" }
        }
    }
    private val wake = Semaphore(0)
    private val cm by lazy { getSystemService(ConnectivityManager::class.java)!! }
    @Volatile private var live = true
    @Volatile private var current: Socket? = null
    @Volatile private var currentNet: Network? = null
    @Volatile private var lastReceived = 0L
    private var worker: Thread? = null
    private val callback = object : ConnectivityManager.NetworkCallback() {
        private var lastNetwork: Network? = null
        private var addresses = emptySet<Pair<InetAddress,Int>>()
        override fun onAvailable(network: Network) {
            if (network != currentNet) reconnect()
            else if (current == null) wake.release()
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
            if (!live || !enabled) return
            checkConnection()
        }
    }
    private fun checkConnection() {
        val last = lastReceived
        if (current == null) wake.release()
        else if (last != 0L && SystemClock.elapsedRealtime() - last > 65000) reconnect()
    }
    private fun reconnect() {
        try { current?.close() } catch (_: IOException) {}
        wake.release()
    }
    override fun onBind(intent: Intent?) = null
    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this,0,Intent(this,Main::class.java),PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this,1,Intent(this,Remote::class.java).setAction(STOP),PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.notice)
            .setContentTitle("ClipNear  ·  " + text).setContentText("仅允许配对电脑按需读取单行文本")
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?,"暂停",stop).build()).build()
    }
    private fun update(text: String) {
        Handler(mainLooper).post {
            if (live && status != text) {
                status = text
                getSystemService(NotificationManager::class.java)!!.notify(1,notification(text))
                sendBroadcast(Intent(STATE).setPackage(packageName))
            }
        }
    }
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)!!
        nm.createNotificationChannel(NotificationChannel(CHANNEL,"远程粘贴",NotificationManager.IMPORTANCE_LOW))
        status = "准备连接"
        startForeground(1,notification(status),ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        cm.registerDefaultNetworkCallback(callback)
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_USER_PRESENT) }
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
        live=false
        unregisterReceiver(screen)
        cm.unregisterNetworkCallback(callback)
        reconnect()
        status="未运行"
        sendBroadcast(Intent(STATE).setPackage(packageName))
        super.onDestroy()
    }

    private fun runLink() {
        val creds=try { credentials() } catch (_: Exception) { update("配对信息失效，请解除后重试"); return }
        val pin=creds.copyOfRange(0,32)
        val retry=RetryPlan()
        while (live && enabled) {
            if (wake.drainPermits()>0) retry.wake()
            val net=cm.activeNetwork
            val caps=net?.let { cm.getNetworkCapabilities(it) }
            if (net==null || caps==null || !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) {
                currentNet=null
                update("等待 Wi-Fi 或有线网络")
                retry.wake()
                if (live) wake.tryAcquire(120,TimeUnit.SECONDS)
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
                        out.write(2)
                        out.write(creds,32,32)
                        if (input.read()!=5) throw IOException()
                        established=true
                        if (ip!=saved && live && enabled) prefs.edit().putString("ip",ip).apply()
                        socket.soTimeout=75000
                        lastReceived=SystemClock.elapsedRealtime()
                        retry.connected()
                        update(CONNECTED)
                        while (live && enabled) {
                            val command=input.read()
                            lastReceived=SystemClock.elapsedRealtime()
                            when (command) {
                                0 -> out.write(0)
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
                } catch (_: Exception) {
                    if (established) update("连接中断，正在重连")
                } finally { lastReceived=0L; current=null }
                if (established || wake.availablePermits()>0) break
            }
            if (live && enabled) {
                val delay=retry.failed()
                update("等待电脑连接，自动重试间隔 ${delay} 秒")
                if (wake.tryAcquire(delay, TimeUnit.SECONDS)) retry.wake()
            }
        }
        creds.fill(0)
    }
}
