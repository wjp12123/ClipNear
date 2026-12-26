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
        private enum class Phase { STOPPED, CONNECTING, SWITCHING, NETWORK, RETRYING, ONLINE, INVALID }
        private var phase=Phase.STOPPED
        val online get() = phase==Phase.ONLINE
        val checking get() = online && active?.probing!=null
        fun diagnose() {
            val r=active ?: return
            if(version.isEmpty()) r.feedback("旧版电脑不支持检测连接")
            else r.checkConnection(force=true,manual=true)
        }
        val invalid get() = phase==Phase.INVALID
        val needsNetwork get() = phase==Phase.NETWORK
        val retrying get() = phase==Phase.RETRYING
        var computer="Windows"
            private set
        var permission=0
            private set
        private var version=""
        fun imagePeer()=active?.current?.takeIf { online && pictureVersion(version) && !it.isClosed }
        val pendingImage get()=active?.offerSlot?.get()!=null
        fun cancelImage() { active?.clearImage() }
        fun offer(c:Context,peer:Socket,image:Photo) {
            val r=active ?: return
            if(peer!==imagePeer() || !c.unlocked() || !r.enabled) return c.feedback("连接已变更，请重新选择")
            val expires=SystemClock.elapsedRealtime()+60000
            r.offerSlot.set(Offer(peer,image,expires))
            r.sendBroadcast(Intent(STATE).setPackage(r.packageName))
            Handler(r.mainLooper).postDelayed({
                if(r.offerSlot.get()?.expires==expires) r.clearImage()
            },60000)
            c.feedback("请在电脑按取用快捷键，60 秒内有效")
        }
        fun diagnostics():String {
            val r=active ?: return "服务未运行"
            val now=SystemClock.elapsedRealtime()
            val uptime=if(online) (now-r.since)/1000 else 0
            val transfer=if(r.transfer==0L) "暂无" else "${r.direction} · ${(now-r.transfer)/1000} 秒前"
            val link=r.currentNet?.label ?: if(r.usbDetected) "已检测到 USB 网卡" else "未检测到 USB 网卡"
            val standby=if(r.usbSession) " · 支持熄屏待机" else ""
            val received=r.lastReceived.takeIf { it!=0L } ?: r.lastReply
            val response=if(received==0L) "暂无" else "${(now-received).coerceAtLeast(0)/1000} 秒前"
            val cooldown=r.routes.cooldown(now)
            val access=if(online) permissionLabel(permission) else "待连接后确认"
            val hint=when {
                needsNetwork->"请开启 USB 共享或连接同一局域网"
                retrying->diagnosticHint(status.substringBefore("，"))
                checking->"正在等待原连接回应"
                cooldown>0 && r.currentNet?.network!=null->"USB 恢复检查还需约 ${(cooldown+999)/1000} 秒"
                else->""
            }
            return "$status\n最近回应  $response\n$access\n$hint\n$link$standby\nWindows ${version.ifEmpty { "未知" }}\n在线 ${uptime/60} 分 ${uptime%60} 秒 · 重连 ${r.reconnects} 次 · 切换 USB ${r.switches} 次\n最近传输  $transfer\n最近断线  ${r.lastIssue}\n\n最近连接事件\n${r.events.joinToString("\n").ifEmpty { "暂无" }}\n\n仅统计本次服务运行，不保存文字。"
        }
        private const val RETRY = "app.clipnear.RETRY"
        private const val STOP = "app.clipnear.STOP"
        // Only accessed on the main thread by the activity, tile and service lifecycle.
        @Volatile private var active: Remote? = null
        fun localUpdate(expected:Release?=null,output:OutputStream?=null):Release? {
            val r=checkNotNull(active)
            val primary=checkNotNull(r.current)
            val path=checkNotNull(r.currentNet)
            val ip=checkNotNull(primary.inetAddress?.hostAddress)
            fun validate()=check(r.live && r.enabled && r.current===primary && !primary.isClosed &&
                r.currentNet==path && r.available(path) && r.unlocked())
            validate()
            val creds=r.credentials()
            r.updating.incrementAndGet()
            try {
                return connect(ip,creds.copyOfRange(0,32),path) { validate() }.use { socket ->
                    validate()
                    socket.outputStream.write(if(expected==null) 10 else 11)
                    socket.outputStream.write(creds,32,32)
                    readLocalUpdate(socket.inputStream,expected,output).also { validate() }
                }
            } finally { r.updating.decrementAndGet(); creds.fill(0) }
        }
        fun fetch(ctx: Context) {
            val service=active
            if (service==null || !ctx.enabled || !online) {
                ctx.feedback("请先启用 ClipNear 并连接电脑")
                return
            }
            if(permission==10) return ctx.feedback("请先在电脑允许手机读取")
            service.fetchText()
        }
        @Volatile var status = "未运行"
        fun start(ctx: Context, retry: Boolean = false, usbAddress:String?=null) {
            val intent=Intent(ctx,Remote::class.java)
            if (retry) intent.action=RETRY
            if(usbAddress!=null) intent.putExtra("usbAddress",usbAddress)
            try { ctx.startForegroundService(intent) }
            catch (_: RuntimeException) {
                if (!online) {
                    phase=Phase.STOPPED
                    status="系统拒绝启动，请打开应用重试"
                }
            }
        }
    }
    private data class Offer(val peer:Socket,val photo:Photo,val expires:Long)
    private val offerSlot=java.util.concurrent.atomic.AtomicReference<Offer?>()
    private val sending=java.util.concurrent.atomic.AtomicBoolean()
    private fun clearImage():Offer? {
        val old=offerSlot.getAndSet(null)
        if(old!=null) sendBroadcast(Intent(STATE).setPackage(packageName))
        return old
    }
    private val fetches=FetchSlot()
    private val events=ArrayDeque<String>()
    private fun recordEvent(text:String) {
        if(events.size==6) events.removeLast()
        events.addFirst(android.text.format.DateFormat.format("HH:mm:ss",System.currentTimeMillis()).toString()+"  "+text)
    }
    private var since=0L
    private var reconnects=0
    private var switches=0
    @Volatile private var lastReply=0L
    private var lastIssue="暂无"
    private var transfer=0L
    private var direction=""
    private fun transferred(way:String) {
        transfer=SystemClock.elapsedRealtime()
        direction=way
    }
    @Volatile private var probing:Socket?=null
    private fun fetchText() {
        if (!unlocked()) return feedback("请先解锁手机")
        val primary=current ?: return feedback("请先连接电脑")
        val net=currentNet ?: return feedback("请先连接电脑")
        val ip=primary.inetAddress?.hostAddress ?: return feedback("连接已断开")
        val images=pictureVersion(version) && permission!=14
        val limit=if(images) 30000L else FetchSlot.TIMEOUT
        val request=fetches.begin(SystemClock.elapsedRealtime(),limit) ?: return feedback("正在取电脑内容")
        val handler=Handler(mainLooper)
        val timeout=Runnable {
            if(fetches.cancel(request) && live && unlocked()) {
                feedback("传输超时，请重试")
                checkConnection(true)
            }
        }
        handler.postDelayed(timeout,limit)
        fun allowed() = live && enabled && current===primary && !primary.isClosed &&
            currentNet==net && available(net) && unlocked() &&
            fetches.current(request,SystemClock.elapsedRealtime())
        Thread({
            val result=runCatching {
                if (!allowed()) throw IOException()
                val creds=credentials()
                try {
                    connect(ip,creds.copyOfRange(0,32),net) { fetches.attach(request,it) }.use { socket ->
                        if (!allowed()) throw IOException()
                        socket.soTimeout=if(images) 10000 else 4000
                        val out=socket.outputStream
                        out.write(if(images)13 else 3)
                        out.write(creds,32,32)
                        when(val content=readContent(DataInputStream(socket.inputStream),images)) {
                            is Received.Text -> content.value
                            is Received.Image -> Photo(content.data).also { it.preview().recycle() }
                        }
                    }
                } finally { creds.fill(0) }
            }
            handler.post {
                handler.removeCallbacks(timeout)
                val valid=allowed()
                if (!fetches.cancel(request) || !live) return@post
                if (!valid) return@post feedback("传输已取消，请保持解锁和连接后重试")
                result.fold({ value ->
                    if(value is Photo) {
                        if(ImageProvider.copy(this,value)){
                            transferred("电脑 → 手机 · 图片")
                            feedback("图片已复制，5 分钟内可粘贴或在首页保存")
                        } else feedback("图片复制失败，请在应用内重试")
                    } else if(value is String && copyDesktop(value)) transferred("电脑 → 手机")
                }, {
                    if(it !is DesktopDenied) checkConnection(true)
                    feedback((it as? DesktopDenied)?.message ?: "传输失败，请检查连接和电脑端版本")
                })
            }
        },"clipnear-fetch").start()
    }
    private val wake = Semaphore(0)
    private val cm by lazy { getSystemService(ConnectivityManager::class.java)!! }
    @Volatile private var live = true
    @Volatile private var current: Socket? = null
    @Volatile private var currentNet: Route? = null
    @Volatile private var usbDetected=false
    private val routes=RoutePlan()
    private val updating=java.util.concurrent.atomic.AtomicInteger()
    private val handoff=java.util.concurrent.atomic.AtomicReference<Pair<UsbLink,String>?>()
    private var scanning=false
    private var nextScan=0L
    private val usbRequest=java.util.concurrent.atomic.AtomicReference<String?>()
    private var stopWatching:(()->Unit)?=null
    private fun available(path:Route)=path.network==null || cm.activeNetwork==path.network
    private val power by lazy { getSystemService(PowerManager::class.java)!! }
    @Volatile private var usbSession=false
    @Volatile private var idleTimeout = idleLimit(0)
    @Volatile private var lastReceived = 0L
    private var worker: Thread? = null
    private val callback = object : ConnectivityManager.NetworkCallback() {
        private var lastNetwork: Network? = null
        private var addresses = emptySet<Pair<InetAddress,Int>>()
        override fun onAvailable(network: Network) {
            if (currentNet?.network?.let { it!=network }==true) reconnect()
            else if (current == null) wake.release()
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (currentNet==null && usable(caps)) wake.release()
        }
        override fun onLost(network: Network) {
            if (network == currentNet?.network) reconnect()
        }
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            val ipv4 = properties.linkAddresses.filter { it.address is Inet4Address }
                .map { it.address to it.prefixLength }.toSet()
            if (lastNetwork == network && currentNet?.network == network && addresses != ipv4) reconnect()
            else if (lastNetwork != network && current == null) wake.release()
            lastNetwork = network
            addresses = ipv4
        }
    }
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action==Intent.ACTION_SCREEN_OFF) {
                fetches.cancel()
                clearImage()
                if(probing!=null){
                    probing=null
                    sendBroadcast(Intent(STATE).setPackage(packageName))
                }
                if(live && enabled && usbSession) {
                    val socket=current ?: return
                    val path=currentNet ?: return
                    recordEvent("熄屏，通知电脑待机")
                    requestHeartbeat(socket,path)
                }
                return
            }
            if (!live || !enabled) return
            if(intent.action==Intent.ACTION_POWER_DISCONNECTED && currentNet?.usb!=null) reconnect()
            else checkConnection(force=usbSession && intent.action==Intent.ACTION_SCREEN_ON)
            if(intent.action==Intent.ACTION_POWER_CONNECTED) {
                for(delay in listOf(3000L,10000L)) Handler(mainLooper).postDelayed({
                    if(live && enabled) {
                        if(current==null) wake.release() else considerUsb()
                    }
                },delay)
            } else if(intent.action==Intent.ACTION_USER_PRESENT) considerUsb()
        }
    }

    // Main-thread triggers only. Keep the working LAN session until the paired PC
    // answers over USB. No periodic timer, no discovery while the screen is off.
    private fun considerUsb() {
        val primary=current ?: return
        fun ready()=live && enabled && online && current===primary && !primary.isClosed &&
            currentNet?.network!=null && version.isNotEmpty() &&
            routes.canSwitch(SystemClock.elapsedRealtime(),power.isInteractive,
                probing!=null || fetches.busy || sending.get() || offerSlot.get()!=null || updating.get()!=0)
        val now=SystemClock.elapsedRealtime()
        if(scanning || now<nextScan || !ready()) return
        nextScan=now+2000L
        scanning=true
        Thread({
            val usb=usbLink()
            val address=if(usb==null) null else runCatching {
                val path=Route(null,usb)
                val hosts=linkedSetOf<String>()
                runCatching { findComputer(path,InetAddress.getByName(usb.broadcast)) }.getOrNull()?.let { hosts.addAll(it) }
                prefs.getString("usb_ip",null)?.takeIf(usb::accepts)?.let { hosts.add(it) }
                val creds=credentials()
                try {
                    hosts.firstOrNull { ip ->
                        if(!live || current!==primary || !power.isInteractive) return@runCatching null
                        try {
                            connect(ip,creds.copyOfRange(0,32),path) {}.use { socket ->
                                socket.soTimeout=2000
                                socket.outputStream.write(12)
                                socket.outputStream.write(creds,32,32)
                                socket.inputStream.read()==5
                            }
                        } catch (_:IOException) { false }
                    }
                } finally { creds.fill(0) }
            }.getOrNull()
            Handler(mainLooper).post {
                scanning=false
                if(usb==null || !ready()) return@post
                if(address==null) {
                    nextScan=SystemClock.elapsedRealtime()+30000
                    recordEvent("USB 验证未通过，保留局域网")
                } else {
                    handoff.set(usb to address)
                    update("USB 已验证，正在切换",Phase.SWITCHING)
                    reconnect(primary)
                }
            }
        },"clipnear-route").start()
    }
    private var probeId=0L
    private var probeStarted=0L
    private var manualProbe=false
    private fun checkConnection(force:Boolean=false,manual:Boolean=false) {
        val primary=current ?: return wake.release()
        val last=lastReceived
        if(last==0L) return
        val elapsed=SystemClock.elapsedRealtime()-last
        val net=currentNet ?: return
        if(primary.isClosed || expired(elapsed,idleTimeout) ||
            (net.usb!=null && version.isEmpty() && (force || elapsed>=10000))) {
            update("正在恢复连接",Phase.CONNECTING)
            return reconnect()
        }
        if(!shouldProbe(version.isNotEmpty(),elapsed,force,idleTimeout==0) || probing!=null) return
        probing=primary
        manualProbe=manual
        val id=++probeId
        probeStarted=SystemClock.elapsedRealtime()
        recordEvent(if(idleTimeout==0) "唤醒，验证原连接" else "正在验证原连接")
        sendBroadcast(Intent(STATE).setPackage(packageName))
        // An acknowledgement on a new socket alone cannot prove the old one still works.
        Handler(mainLooper).postDelayed({
            if(probeId!=id || probing!==primary) return@postDelayed
            probing=null
            if(live && enabled && current===primary && lastReceived!=last) {
                reportProbe(lastReceived)
            } else if(live && enabled && current===primary) {
                update("电脑未回应，正在重连",Phase.CONNECTING)
                reconnect(primary)
            }
        },if(net.usb!=null) 3000 else 5000)
        requestHeartbeat(primary,net)
    }
    private fun reportProbe(received:Long) {
        val text="原连接正常 · ${(received-probeStarted).coerceAtLeast(0)} ms"
        recordEvent(text)
        if(manualProbe) feedback(text)
        sendBroadcast(Intent(STATE).setPackage(packageName))
    }
    private fun requestHeartbeat(primary:Socket,net:Route) {
        val ip=primary.inetAddress?.hostAddress ?: return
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
    private fun reconnect(expected:Socket?=current) {
        if(expected!==current) return
        fetches.cancel()
        try { expected?.close() } catch (_: IOException) {}
        wake.release()
    }
    override fun onBind(intent: Intent?) = null
    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this,0,Intent(this,Main::class.java),PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this,1,Intent(this,Remote::class.java).setAction(STOP),PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.notice)
            .setContentTitle("ClipNear  ·  " + text).setContentText("按需传输文字和图片 · 仅限配对设备")
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?,"暂停",stop).build()).build()
    }
    private fun update(text:String,next:Phase=Phase.RETRYING,name:String="Windows",pcVersion:String="",grant:Int=0,switched:Boolean=false) {
        Handler(mainLooper).post {
            if (live && (status!=text || phase!=next || computer!=name || permission!=grant || version!=pcVersion)) {
                if(next==Phase.ONLINE && phase!=Phase.ONLINE) {
                    if(switched) switches++ else if(since!=0L) reconnects++
                    if(phase==Phase.SWITCHING && !switched) recordEvent("USB 切换未完成，已恢复原连接方式")
                    since=SystemClock.elapsedRealtime()
                    recordEvent(text)
                }
                if(next!=Phase.ONLINE && phase==Phase.ONLINE) {
                    val reason=text.substringBefore("，")
                    if(next!=Phase.SWITCHING) lastIssue=reason
                    recordEvent(reason)
                }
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
        if(Build.VERSION.SDK_INT>=36) stopWatching=runCatching {
            watchTethers { names ->
                if(live) {
                    val link=currentNet?.usb
                    if(link!=null && link.name !in names) reconnect()
                    else if(current==null) wake.release()
                    else if(names.any(::usbName)) considerUsb()
                }
            }
        }.getOrNull()
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screen,filter,RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(screen,filter)
    }
    override fun onStartCommand(intent: Intent?, flags: Int,startId: Int): Int {
        if (intent?.action == STOP) prefs.edit().putBoolean("enabled",false).apply()
        if (!enabled || !Settings.canDrawOverlays(this)) { stopSelf(); return START_NOT_STICKY }
        if(lastReceived==0L) intent?.getStringExtra("usbAddress")?.takeIf(::privateIp)?.let { usbRequest.set(it) }
        if (worker?.isAlive != true) {
            worker=Thread({ runLink() },"clipnear-link").apply { start() }
        } else if (intent?.action==RETRY && lastReceived==0L) {
            reconnect()
        } else {
            checkConnection()
            considerUsb()
        }
        return START_STICKY
    }
    override fun onDestroy() {
        permission=0
        version=""
        active=null
        live=false
        clearImage()
        unregisterReceiver(screen)
        stopWatching?.invoke()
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

    private fun respond(out:OutputStream,images:Boolean):Boolean {
        val peer=current ?: throw IOException()
        val started=SystemClock.elapsedRealtime()
        fun allowed()=live && enabled && current===peer && !peer.isClosed && unlocked() &&
            SystemClock.elapsedRealtime()-started<30000
        if(!allowed()){out.write(2);return false}
        val offer=clearImage()
        if(offer!=null && (offer.peer!==peer || offer.expires<=started || !images)) {
            out.write(9);return false
        }
        var image=offer?.photo
        var uri:android.net.Uri?=null
        if(image==null) {
            val capture:((android.net.Uri)->Unit)?=if(images) ({ value->uri=value }) else null
            val reply=readOnce(capture,::allowed)
            try {
                if(reply[0].toInt()!=11) {
                    if(!allowed()){out.write(2);return false}
                    out.write(reply)
                    if(reply[0].toInt()==1) Handler(mainLooper).post { if(live) transferred("手机 → 电脑") }
                    return false
                }
            } finally { reply.fill(0) }
            image=try { loadPhoto(checkNotNull(uri)) }
                catch(_:TooLarge){out.write(10);return false}
                catch(_:Exception){out.write(9);return false}
        }
        if(!allowed()){out.write(2);return false}
        val bytes=image.bytes
        out.write(11)
        DataOutputStream(out).writeInt(bytes.size)
        for(offset in bytes.indices step 65536) {
            if(!allowed()) throw IOException()
            out.write(bytes,offset,minOf(65536,bytes.size-offset))
        }
        Handler(mainLooper).post { if(live) transferred("手机 → 电脑 · 图片") }
        return true
    }
    private fun runLink() {
        val creds=try { credentials() } catch (_: Exception) { update("配对信息失效，请解除后重试",Phase.INVALID); return }
        val pin=creds.copyOfRange(0,32)
        val retry=RetryPlan()
        val sessions=SessionPlan()
        var next:Pair<Route,String>?=null
        var previousUsb:UsbLink?=null
        while (live && enabled) {
            val woke=wake.drainPermits()>0
            if (woke) retry.wake()
            val usb=usbLink()
            val network=cm.activeNetwork?.takeIf { cm.getNetworkCapabilities(it)?.let(::usable)==true }
            val savedUsb=usb?.let { prefs.getString("usb_ip",null)?.takeIf(it::accepts) }
            val manual=usbRequest.getAndSet(null)
            val target=handoff.getAndSet(null)?.takeIf { it.first==usb && power.isInteractive }
            val hosts=linkedSetOf<Pair<Route,String>>()
            if(manual==null && target!=null) hosts.add(Route(null,target.first) to target.second)
            val lanFirst=target==null && routes.preferLan(SystemClock.elapsedRealtime())
            if(manual==null && target==null) next?.takeIf { (path,_) -> (path.usb==null || path.usb==usb) && available(path) }?.let { hosts.add(it) }
            next=null
            if(manual!=null) {
                // One explicit attempt if the OS hides the downstream interface.
                hosts.add(Route(null,usb?.takeIf { it.accepts(manual) }) to manual)
            } else if(hosts.isEmpty() || target!=null) {
                if (usb!=null && target==null) {
                    val path=Route(null,usb)
                    if((!lanFirst || network==null || savedUsb==null) && ((savedUsb==null && (usb!=previousUsb || woke)) || retry.discover)) {
                        try {
                            findComputer(path,InetAddress.getByName(usb.broadcast)).forEach { hosts.add(path to it) }
                        } catch (_:Exception) {}
                    }
                    if(savedUsb!=null) hosts.add(path to savedUsb)
                }
                if(network!=null) {
                    val path=Route(network)
                    if(retry.discover && target==null) {
                        try {
                            val broadcast=cm.getLinkProperties(network)?.interfaceName?.let { NetworkInterface.getByName(it) }
                                ?.interfaceAddresses?.firstNotNullOfOrNull { it.broadcast } ?: InetAddress.getByName("255.255.255.255")
                            findComputer(path,broadcast).forEach { hosts.add(path to it) }
                        } catch (_:Exception) {}
                    }
                    prefs.getString(path.key,null)?.let { hosts.add(path to it) }
                }
            }
            previousUsb=usb
            usbDetected=usb!=null
            if(hosts.isEmpty() && network==null && usb==null) {
                currentNet=null
                update("等待 USB 共享或局域网",Phase.NETWORK)
                retry.wake()
                if(live && wake.tryAcquire(retry.networkWait(woke),TimeUnit.SECONDS)) retry.networkFound()
                continue
            }
            retry.networkFound()
            var negotiate=false
            var issue=if(usb!=null) "USB 未发现电脑" else "连接中断"
            for ((net,ip) in if(lanFirst) hosts.sortedBy { it.first.usb!=null } else hosts) {
                if (!live || !enabled || usbRequest.get()!=null) break
                if(!available(net)) continue
                currentNet=net
                var established=false
                var awaitingHello=false
                try {
                    connect(ip,pin,net) {
                        current=it
                        if (!live || !enabled || !available(net) || usbRequest.get()!=null) throw IOException()
                    }.use { socket ->
                        val input=socket.inputStream
                        val out=socket.outputStream
                        // Older desktops close unknown sessions. Retry their original handshake.
                        val kind=sessions.start(net.usb!=null)
                        val modern=kind==7 || kind==9
                        val useName=kind>=5
                        awaitingHello=true
                        out.write(kind)
                        out.write(creds,32,32)
                        if(useName){
                            val model=deviceLabel(Build.MODEL,"Android").encodeToByteArray()
                            out.write(model.size)
                            out.write(model)
                        }
                        if(modern){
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
                        val pcVersion=if(modern) {
                            val size=input.read()
                            if(size !in 1..32) throw IOException()
                            val bytes=ByteArray(size)
                            DataInputStream(input).readFully(bytes)
                            bytes.decodeToString().also { if(!it.matches(Regex("[A-Za-z0-9.-]+"))) throw IOException() }
                        }else ""
                        var grant=if(modern) input.read().also { if(it !in 10..15) throw IOException() } else 0
                        sessions.connected()
                        established=true
                        if (live && enabled && prefs.getString(net.key,null)!=ip) prefs.edit().putString(net.key,ip).apply()
                        usbSession=kind==9
                        idleTimeout=idleLimit(0)
                        socket.soTimeout=idleTimeout
                        lastReceived=SystemClock.elapsedRealtime()
                        retry.connected(lastReceived)
                        if(net.network!=null) Handler(mainLooper).postDelayed({ considerUsb() },2500)
                        update("已连接 · ${net.label}",Phase.ONLINE,pc,pcVersion,grant,
                            target!=null && net.usb==target.first && ip==target.second)
                        while (live && enabled) {
                            val command=input.read()
                            if(command<0) throw EOFException()
                            val statusFrame=modern && command in 10..15
                            val response=if(command==0 || statusFrame) heartbeat(kind,power.isInteractive) else 0
                            val timeout=if(kind==9 && command==1) idleTimeout else idleLimit(response,kind)
                            if (idleTimeout!=timeout) {
                                idleTimeout=timeout
                                socket.soTimeout=idleTimeout
                            }
                            lastReceived=SystemClock.elapsedRealtime()
                            val checked=probing
                            if(checked!=null && checked===current) {
                                val received=lastReceived
                                Handler(mainLooper).post {
                                    if(live && probing===checked && received>=probeStarted) {
                                        probing=null
                                        reportProbe(received)
                                    }
                                }
                            }
                            if(net.network!=null && statusFrame && power.isInteractive) {
                                Handler(mainLooper).post { considerUsb() }
                            }
                            when (command) {
                                in 10..15 -> {
                                    if(!statusFrame) throw IOException()
                                    out.write(response)
                                    if(grant!=command) {
                                        grant=command
                                        update("已连接 · ${net.label}",Phase.ONLINE,pc,pcVersion,grant)
                                    }
                                }
                                0 -> out.write(response)
                                1 -> {
                                    sending.set(true)
                                    try {
                                        respond(out,pictureVersion(pcVersion))
                                        // A hotkey and a wake can share one desktop event. Confirm
                                        // the screen state again if the read arrived before the heartbeat.
                                        if(idleTimeout==0 && power.isInteractive) {
                                            val peer=current
                                            Handler(mainLooper).post {
                                                if(live && enabled && current===peer && idleTimeout==0) checkConnection(true)
                                            }
                                        }
                                    } finally { sending.set(false) }
                                }
                                else -> throw IOException()
                            }
                        }
                    }
                } catch (e: Exception) {
                    if(awaitingHello && e is IOException && e !is java.io.InterruptedIOException &&
                        wake.availablePermits()==0 && available(net) && sessions.rejected()) {
                        // Retry compatibility handshakes only with this certificate-pinned peer.
                        next=net to ip
                        negotiate=true
                    }
                    issue=linkIssue(e)
                } finally {
                    val now=SystemClock.elapsedRealtime()
                    if(established) retry.disconnected(now)
                    if(net.usb!=null && (established || target!=null)) routes.usbLost(now)
                    if(established && lastReceived!=0L) lastReply=lastReceived
                    lastReceived=0L
                    usbSession=false
                    probing=null
                    current=null
                    currentNet=null
                    clearImage()
                    fetches.cancel()
                }
                if (established || negotiate || usbRequest.get()!=null) break
            }
            if (live && enabled) {
                if(usbRequest.get()!=null || handoff.get()!=null) continue
                if(negotiate) {
                    wake.tryAcquire(300,TimeUnit.MILLISECONDS)
                    continue
                }
                val delay=retry.failed(!power.isInteractive,savedUsb!=null)
                update("$issue，${delay} 秒后重试")
                if (wake.tryAcquire(delay, TimeUnit.SECONDS)) retry.wake()
            }
        }
        creds.fill(0)
    }
}
