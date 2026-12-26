package app.clipnear

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.text.InputType
import android.view.*
import android.view.inputmethod.InputMethodManager
import android.widget.*
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class Main : Activity() {
    private val ink = Color.rgb(20,42,56)
    private val subtle = Color.rgb(77,98,112)
    private val green = Color.rgb(0,108,94)
    private val mint = Color.rgb(220,243,236)
    private fun dp(v: Int)=(resources.displayMetrics.density*v).toInt()
    private fun shape(c:Int,r:Int)=GradientDrawable().apply { setColor(c); cornerRadius=dp(r).toFloat() }
    private fun LinearLayout.place(view: View,top: Int=0,height: Int=-2) {
        addView(view,LinearLayout.LayoutParams(-1,if(height<0) height else dp(height)).apply { topMargin=dp(top) })
    }
    private fun label(value:String,size:Int,color:Int=ink,bold:Boolean=false) =
        TextView(this).apply {
            text=value; textSize=size.toFloat(); setTextColor(color)
            setLineSpacing(dp(2).toFloat(),1f)
            if (bold) setTypeface(Typeface.DEFAULT,Typeface.BOLD)
        }
    private fun button(textValue:String,solid:Boolean=false,action:()->Unit)=Button(this).apply {
        isAllCaps=false; text=textValue; textSize=16f
        background=shape(if(solid) green else mint,15)
        setTextColor(if(solid) Color.WHITE else green); elevation=0f; stateListAnimator=null
        setOnClickListener { action() }
    }
    private lateinit var body:LinearLayout
    private lateinit var state:TextView
    private lateinit var note:TextView
    private lateinit var scan:Button
    private var pendingInvite:Invite?=null
    @Volatile private var cancelled=false
    private lateinit var address:EditText
    private lateinit var primary:Button
    private lateinit var choose:Button
    private lateinit var save:Button
    private lateinit var retry:Button
    private lateinit var usb:Button
    private lateinit var fetch:Button
    private lateinit var permission:Button
    private lateinit var forget:Button
    private lateinit var heading:TextView
    private var busy=false
    @Volatile private var pairingSocket:Socket?=null
    private var confirm:AlertDialog?=null
    private val changes=object:BroadcastReceiver() {
        override fun onReceive(context:Context,intent:Intent) { render() }
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE,WindowManager.LayoutParams.FLAG_SECURE)
        val scroll=ScrollView(this).apply { setBackgroundColor(Color.rgb(242,247,246)) }
        body=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL; isFocusableInTouchMode=true
            setPadding(dp(22),dp(22),dp(22),dp(30))
        }
        scroll.addView(body)
        setContentView(scroll)
        if (Build.VERSION.SDK_INT>=30) {
            scroll.setOnApplyWindowInsetsListener { v,win ->
                val i=win.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                v.setPadding(i.left,i.top,i.right,i.bottom)
                WindowInsets.CONSUMED
            }
        }
        body.place(label("ClipNear",29,ink,true))
        body.place(label("文字和图片   ·   局域网   /   ${packageManager.getPackageInfo(packageName,0).versionName}",14,subtle),2)
        fun section()=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL; background=shape(Color.WHITE,21)
            setPadding(dp(19),dp(18),dp(19),dp(19))
        }
        val card=section()
        state=label("",14,green,true).apply {
            setPadding(dp(12),dp(7),dp(12),dp(7))
            accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        card.addView(state,LinearLayout.LayoutParams(-2,-2))
        heading=label("",22,ink,true); card.place(heading,10)
        note=label("",15,subtle); card.place(note,8)
        scan=button("扫码配对") { scanComputer() }
        card.place(scan,14,50)
        address=EditText(this).apply {
            hint="电脑 IPv4 地址"; setSingleLine()
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO
            setText(prefs.getString("ip",""))
            textSize=17f; setTextColor(ink)
        }
        card.place(address,10,52)
        permission=button("授权显示悬浮窗") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,Uri.parse("package:$packageName")))
        }
        card.place(permission,12,49)
        retry=button("立即重试",true) {
            if(Remote.online) Remote.diagnose() else Remote.start(this,retry=true)
            retry.isEnabled=false
            retry.postDelayed({ retry.isEnabled=true },2000)
        }
        card.place(retry,12,51)
        usb=button("手动连接 USB 地址") {
            val input=EditText(this).apply {
                hint="电脑的 USB 网卡 IPv4 地址"
                setSingleLine()
                importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO
                setText(prefs.getString("usb_ip",""))
            }
            val dialog=AlertDialog.Builder(this).setTitle("USB 网络共享")
                .setMessage("手机先开启 USB 网络共享，再输入电脑在该网卡上的地址。仍会验证原配对。")
                .setView(input).setNegativeButton("取消",null).setPositiveButton("连接",null).show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val ip=input.text.toString().trim()
                if(!privateIp(ip)) input.error="请输入局域网 IPv4 地址"
                else {
                    dialog.dismiss()
                    if(enabled && !Remote.online) Remote.start(this,retry=true,usbAddress=ip)
                }
            }
        }
        card.place(usb,10,48)
        fetch=button("复制电脑文字到手机",true) { Remote.fetch(this) }
        card.place(fetch,12,51)
        choose=button("选图给电脑") {
            if(Remote.pendingImage) Remote.cancelImage()
            else try {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .putExtra(Intent.EXTRA_MIME_TYPES,arrayOf("image/png","image/jpeg")),5)
            } catch(_:ActivityNotFoundException){ feedback("请从相册分享图片到 ClipNear") }
        }
        card.place(choose,10,48)
        save=button("保存收到的图片到相册") {
            ImageProvider.recent()?.takeIf { unlocked() }?.let { savePhoto(it) } ?: feedback("图片已过期或手机未解锁")
        }
        card.place(save,10,48)
        primary=button("") {
            when {
                busy -> {
                    if(confirm==null) cancelPair()
                }
                !paired -> begin()
                enabled -> {
                    prefs.edit().putBoolean("enabled",false).apply()
                    stopService(Intent(this,Remote::class.java))
                    render()
                }
                else -> {
                    if(!saveAddress()) return@button
                    prefs.edit().putBoolean("enabled",true).apply()
                    Remote.start(this); render()
                }
            }
        }
        card.place(primary,12,51)
        forget=button("解除配对") {
            AlertDialog.Builder(this).setTitle("解除配对？").setMessage("手机将清除连接信息。再次配对前，请在电脑端也解除配对。")
                .setNegativeButton("取消",null).setPositiveButton("解除") { _,_ ->
                    stopService(Intent(this,Remote::class.java))
                    prefs.edit().clear().apply(); address.setText(""); render()
                }.show()
        }
        card.place(forget,10,48)
        body.place(card,16)
        val tools=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
        tools.addView(button("本地诊断") {
            val local=packageManager.getPackageInfo(packageName,0).versionName
            AlertDialog.Builder(this).setTitle("本地诊断").setMessage("Android $local\n"+Remote.diagnostics())
                .setPositiveButton("关闭",null).show()
        },LinearLayout.LayoutParams(0,dp(48),1f))
        updateButton=button("检查更新") {
            AlertDialog.Builder(this).setTitle("选择更新来源")
                .setItems(arrayOf("已配对的电脑 · 无需互联网","Gitee · 在线发布版")) { _,i ->
                    if(i==0 && !Remote.online) feedback("请先连接已配对的电脑")
                    else checkUpdates(i==0)
                }
                .setNegativeButton("取消",null).show()
        }
        tools.addView(updateButton,
            LinearLayout.LayoutParams(0,dp(48),1f).apply { leftMargin=dp(10) })
        body.place(tools,12)
        val guide=section()
        guide.place(label("手机 → 电脑",17,ink,true))
        guide.place(label("手机复制文字或图片，也可选图或从相册分享。电脑按快捷键取用。默认 Ctrl + Alt + V，可在电脑面板修改。",14,subtle),6)
        guide.place(label("电脑 → 手机",17,ink,true),16)
        guide.place(label("在电脑授权后，点上方复制按钮或控制中心的「取电脑内容」。仅对自己的设备开启长期授权。",14,subtle),6)
        if(Build.VERSION.SDK_INT>=33) guide.place(button("添加到控制中心") { addTile() },12,48)
        body.place(guide,16)
        body.place(label("隐私与后台运行",17,ink,true),20)
        body.place(label("仅配对自己的设备。读取手机文字时会短暂显示悬浮窗。允许后台自启动后，重启并首次解锁会尝试重连，暂停后不再自启。",14,subtle),6)
        body.place(button("打开应用设置") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:$packageName")))
        },12,48)
        body.place(button("校验安装包") { choosePackage() },10,48)
        if(Build.VERSION.SDK_INT>=33) registerReceiver(changes, IntentFilter(Remote.STATE), RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(changes,IntentFilter(Remote.STATE))
        render()
    }
    private lateinit var updateButton:Button
    private var checkingRelease=false
    private var expectedDigest:String?=null
    private fun checkUpdates(local:Boolean) {
        if(checkingRelease) return
        checkingRelease=true
        expectedDigest=null
        feedback("正在检查更新")
        Thread {
            val result=runCatching { if(local) Remote.localUpdate() else checkRelease() }
            runOnUiThread {
                checkingRelease=false
                if(isFinishing || isDestroyed) return@runOnUiThread
                val release=result.getOrNull()
                if(release==null) {
                    feedback(when {
                        local && result.isSuccess -> "电脑未内置安装包，可改用 Gitee"
                        local -> "电脑未响应，请确认已连接且电脑端支持本地更新（test5 起）"
                        result.isSuccess -> "尚未发布更新清单"
                        else -> "无法检查更新，请检查网络或稍后再试"
                    })
                    return@runOnUiThread
                }
                expectedDigest=release.digest
                val installed=packageManager.getPackageInfo(packageName,0)
                val newer=release.code>installed.longVersionCode
                val source=if(local) "已配对的电脑" else "Gitee"
                val dialog=AlertDialog.Builder(this)
                    .setTitle(if(newer) "发现新版 ${release.version}" else "未发现更高版本")
                    .setMessage("当前版本 ${installed.versionName}\n$source · ${release.version}\n${release.notes}\n\n下载后自动校验，安装前会请你确认。")
                    .setNegativeButton("关闭",null)
                if(newer) dialog.setPositiveButton("下载并安装") { _,_ -> installUpdate(release,local) }
                dialog.show()
            }
        }.start()
    }
    private fun installUpdate(release:Release,local:Boolean) {
        if(checkingRelease) return
        checkingRelease=true
        updateButton.text="正在下载并校验…"
        updateButton.isEnabled=false
        Thread {
            val result=runCatching { fetchUpdate(release,local) }
            runOnUiThread {
                checkingRelease=false
                if(isFinishing || isDestroyed) return@runOnUiThread
                updateButton.text="检查更新"
                updateButton.isEnabled=true
                val uri=result.getOrNull()
                if(uri==null) {
                    val reason=if(result.exceptionOrNull() is IllegalArgumentException)
                        "安装包校验失败，已停止安装。请重新检查更新。" else "下载失败，请检查网络和剩余空间后重试。"
                    feedback(reason)
                    return@runOnUiThread
                }
                val install=Intent(Intent.ACTION_VIEW).setDataAndType(uri,APK_TYPE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try { startActivity(install) }
                catch (_:RuntimeException) { feedback("安装包已校验，请在系统下载目录打开") }
            }
        }.start()
    }
    @Suppress("DEPRECATION")
    private fun choosePackage() {
        if(expectedDigest==null) return feedback("请先检查更新，获取对应版本的校验值")
        val picker=Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(APK_TYPE)
        try { startActivityForResult(picker,4) }
        catch (_:ActivityNotFoundException) { feedback("未找到文件选择器") }
    }
    private fun verifyDownload(uri:Uri) {
        val digest=expectedDigest ?: return feedback("请重新检查更新后再校验")
        if(uri.scheme!="content") return feedback("请从文件选择器选择下载的 APK")
        Thread {
            val result=runCatching {
                contentResolver.openInputStream(uri)?.use { verifyPackage(it,digest) }
            }.getOrNull()
            runOnUiThread {
                if(!isFinishing && !isDestroyed) feedback(when(result){
                    true -> "SHA-256 与更新清单一致"
                    false -> "校验不符，请勿安装此文件"
                    else -> "无法读取所选文件"
                })
            }
        }.start()
    }
    private fun addTile() {
        if(Build.VERSION.SDK_INT<33) return
        val manual="请在控制中心编辑开关，添加「取电脑内容」"
        try {
            getSystemService(StatusBarManager::class.java)!!.requestAddTileService(
                ComponentName(this,FetchTile::class.java),"取电脑内容",
                android.graphics.drawable.Icon.createWithResource(this,R.drawable.notice),mainExecutor
            ) { result ->
                feedback(when(result){
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "已添加到控制中心"
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "控制中心已有此磁贴"
                    else -> manual
                })
            }
        } catch (_:RuntimeException) { feedback(manual) }
    }
    override fun onResume() {
        super.onResume()
        if (enabled && Settings.canDrawOverlays(this)) Remote.start(this)
        render()
    }
    private fun cancelPair() {
        cancelled=true
        try { pairingSocket?.close() } catch (_: java.io.IOException) {}
    }
    override fun onDestroy() {
        cancelPair()
        confirm?.dismiss()
        unregisterReceiver(changes)
        super.onDestroy()
    }
    private fun render() {
        val allowed=Settings.canDrawOverlays(this)
        state.text="●  "+when { busy->"正在配对"; !paired->"尚未配对"; !enabled->"已暂停"; !allowed->"缺少悬浮窗权限"; Remote.checking->"正在检查连接"; else->Remote.status }
        val online=Remote.online
        val warning=paired && enabled && (!allowed || Remote.invalid || Remote.retrying || Remote.needsNetwork)
        val connected=enabled && allowed && online && !Remote.checking
        state.setTextColor(when { warning->Color.rgb(140,72,10); connected->green; else->subtle })
        state.background=shape(when { warning->Color.rgb(255,241,221); connected->mint; else->Color.rgb(235,240,244) },15)
        heading.text=when {
            busy->"正在等待配对确认"
            !paired->"连接你的电脑"
            !enabled->"恢复远程粘贴"
            !allowed->"需要悬浮窗权限"
            Remote.invalid->"需要重新配对"
            Remote.needsNetwork->"等待网络共享或局域网"
            Remote.retrying->"正在自动重连"
            online->Remote.computer
            else->"正在连接电脑"
        }
        note.text=when {
            busy->"请保持电脑配对窗口打开。在两端确认相同的配对码。"
            !paired->"开启 USB 网络共享或连接同一局域网。在电脑点「开始配对」，扫码或输入电脑地址。"
            Remote.invalid && enabled->"请先核实电脑和手机配对状态。若配对信息失效，请在两端解除后重新配对。"
            !enabled->"地址有变化时，可在这里更新电脑地址。"
            !allowed->"请允许 ClipNear 显示悬浮窗，返回后将自动尝试连接。"
            Remote.needsNetwork->"可用数据线连接电脑并开启 USB 网络共享，或连接电脑所在的局域网。若未识别共享网卡，可手动输入电脑地址。"
            Remote.retrying->diagnosticHint(Remote.status.substringBefore("，"))
            !online->"正在连接配对电脑，未识别共享网卡时可手动输入电脑地址。"
            Remote.checking->"等待配对电脑通过原连接回应，超时后会自动重连。"
            Remote.permission==10->"请在电脑端选择授权期限。未授权时仍可在电脑上取手机内容。"
            else->permissionLabel(Remote.permission)+"。复制成功会替换手机剪贴板。"
        }
        // Discovery can update the saved IP while the address field is hidden.
        if (paired && !enabled && address.visibility==View.GONE) address.setText(prefs.getString("ip",""))
        scan.visibility=if(!paired && allowed && !busy) View.VISIBLE else View.GONE
        address.visibility=if(enabled || busy) View.GONE else View.VISIBLE
        choose.visibility=if(connected && Remote.imagePeer()!=null) View.VISIBLE else View.GONE
        choose.text=if(Remote.pendingImage) "待电脑取图 · 点击取消" else "选图给电脑"
        save.visibility=if(ImageProvider.recent()!=null) View.VISIBLE else View.GONE
        fetch.text=if(Remote.imagePeer()!=null && Remote.permission!=14) "复制电脑文字或图片" else "复制电脑文字到手机"
        fetch.visibility=if(connected && Remote.permission!=10) View.VISIBLE else View.GONE
        retry.visibility=if(enabled && allowed && !Remote.invalid && !Remote.checking) View.VISIBLE else View.GONE
        retry.text=if(online) "检测连接" else "立即重试"
        usb.visibility=if(online) View.GONE else retry.visibility
        permission.visibility=if(allowed) View.GONE else View.VISIBLE
        forget.visibility=if(paired) View.VISIBLE else View.GONE
        primary.text=when { busy && confirm==null->"取消连接"; busy->"正在确认配对"; !paired->"使用地址配对"; enabled->"暂停远程粘贴"; else->"启用远程粘贴" }
        primary.isEnabled=if(busy) confirm==null else enabled || allowed
        primary.alpha=if(primary.isEnabled) 1f else .45f
        address.isEnabled=!busy
    }
    private fun saveAddress():Boolean {
        val ip=address.text.toString().trim()
        if(!privateIp(ip)) { address.error="请输入电脑的局域网 IPv4 地址";return false }
        prefs.edit().putString("ip",ip).apply()
        return true
    }
    @Suppress("DEPRECATION")
    private fun scanComputer() {
        if(busy || paired) return
        if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA),2)
        else startActivityForResult(Intent(this,Scan::class.java),3)
    }
    @Deprecated("Activity result callback")
    override fun onActivityResult(request:Int,result:Int,data:Intent?) {
        super.onActivityResult(request,result,data)
        if(request==5 && result==RESULT_OK){data?.data?.let { choosePhoto(it) };return}
        if(request==4 && result==RESULT_OK) { data?.data?.let { verifyDownload(it) }; return }
        if(request!=3 || result!=RESULT_OK || busy || paired) return
        val invite=parseInvite(data?.getStringExtra("invite") ?: return) ?: return
        begin(invite)
    }
    private fun begin(invite:Invite?=null) {
        if(!Settings.canDrawOverlays(this) || (invite==null && !saveAddress())) return
        if (Build.VERSION.SDK_INT>=33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean("asked",false)) {
            pendingInvite=invite
            prefs.edit().putBoolean("asked",true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),1)
            return
        }
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(address.windowToken,0)
        val ip=address.text.toString().trim()
        cancelled=false
        busy=true; render()
        Thread {
            val success=try {
                pair(ip,invite,{
                    pairingSocket=it
                    if(cancelled) throw java.util.concurrent.CancellationException()
                }) { code ->
                    val wait=CountDownLatch(1)
                    var accepted=false
                    runOnUiThread {
                        if(cancelled || isDestroyed || isFinishing) { wait.countDown();return@runOnUiThread }
                        confirm=AlertDialog.Builder(this).setTitle("核对电脑配对码")
                            .setMessage(code+"\n\n请核对全部字符。仅当电脑也显示相同配对码时，两端分别确认。")
                            .setPositiveButton("一致，配对") { _,_-> accepted=true }
                            .setNegativeButton("拒绝",null)
                            .setOnDismissListener { wait.countDown() }.show()
                        render()
                    }
                    wait.await(85,TimeUnit.SECONDS) && accepted && !cancelled
                }
                true
            } catch (_:Exception) { false } finally { pairingSocket=null }
            runOnUiThread {
                if(isDestroyed || isFinishing) return@runOnUiThread
                confirm?.dismiss()
                confirm=null
                busy=false
                if(success) Remote.start(this)
                render()
                if(!success && !cancelled) {
                    note.text="配对未完成。请在电脑重新开启配对，扫描新码或手动输入地址。"
                }
            }
        }.start()
    }
    override fun onRequestPermissionsResult(code:Int,permissions:Array<out String>,results:IntArray) {
        super.onRequestPermissionsResult(code,permissions,results)
        if(busy || paired) return
        if(code==1) {
            val invite=pendingInvite
            pendingInvite=null
            begin(invite)
        } else if(code==2) {
            if(results.firstOrNull()==PackageManager.PERMISSION_GRANTED) scanComputer()
            else feedback("未授权相机，仍可手动输入电脑地址")
        }
    }
}
