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
    private lateinit var address:EditText
    private lateinit var primary:Button
    private lateinit var retry:Button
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
        val scroll=ScrollView(this)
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
        body.place(label("手机 → Windows   /   ${packageManager.getPackageInfo(packageName,0).versionName}",14,subtle),2)
        val card=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL; background=shape(Color.WHITE,21)
            setPadding(dp(19),dp(18),dp(19),dp(19))
        }
        state=label("",14,green,true); card.place(state)
        heading=label("",22,ink,true); card.place(heading,10)
        note=label("",15,subtle); card.place(note,8)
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
            Remote.start(this,retry=true)
            retry.isEnabled=false
            retry.postDelayed({ retry.isEnabled=true },2000)
        }
        card.place(retry,12,51)
        fetch=button("取电脑文字并覆盖手机剪贴板") { Remote.fetch(this) }
        card.place(fetch,12,51)
        primary=button("",true) {
            when {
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
        body.place(card,22)
        body.place(label("只在你按下快捷键时读取",17,ink,true),23)
        body.place(label("手机需解锁。读取时会短暂显示提示并获取焦点，可能打断输入。不会同步历史，也不会覆盖电脑剪贴板。",14,subtle),6)
        body.place(label("重启后自动恢复",17,ink,true),18)
        body.place(label("允许本应用后台自启动。重启并首次解锁后会尝试重连，暂停后不再自启。",14,subtle),6)
        body.place(button("打开应用设置") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:$packageName")))
        },12,46)
        if(Build.VERSION.SDK_INT>=33) registerReceiver(changes, IntentFilter(Remote.STATE), RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(changes,IntentFilter(Remote.STATE))
        render()
    }
    override fun onResume() {
        super.onResume()
        if (enabled && Settings.canDrawOverlays(this)) Remote.start(this)
        render()
    }
    override fun onDestroy() {
        confirm?.dismiss()
        try { pairingSocket?.close() } catch (_: java.io.IOException) {}
        unregisterReceiver(changes)
        super.onDestroy()
    }
    private fun render() {
        val allowed=Settings.canDrawOverlays(this)
        state.text="●  "+when { busy->"正在配对"; !paired->"尚未配对"; !enabled->"已暂停"; !allowed->"缺少悬浮窗权限"; else->Remote.status }
        val online=Remote.status==Remote.CONNECTED
        heading.text=when {
            !paired->"连接你的电脑"
            !enabled->"恢复远程粘贴"
            !allowed->"需要悬浮窗权限"
            online->"Ctrl + Alt + V"
            else->"正在连接电脑"
        }
        note.text=when {
            !paired->"连接同一局域网，在电脑端点击「开始配对」，输入电脑上显示的地址。"
            !enabled->"地址有变化时，可在这里更新电脑地址。"
            !allowed->"请允许 ClipNear 显示悬浮窗，返回后将自动尝试连接。"
            !online->"请确认电脑端已运行，两端连接同一局域网。换网后会自动查找已配对的电脑。"
            else->"手机复制后，在电脑按快捷键粘贴。反向取文请先在电脑托盘授权，可将「取电脑文字」添加到控制中心。"
        }
        // Discovery can update the saved IP while the address field is hidden.
        if (paired && !enabled && address.visibility==View.GONE) address.setText(prefs.getString("ip",""))
        address.visibility=if(enabled) View.GONE else View.VISIBLE
        fetch.visibility=if(enabled && allowed && online) View.VISIBLE else View.GONE
        retry.visibility=if(enabled && allowed && !online) View.VISIBLE else View.GONE
        permission.visibility=if(allowed) View.GONE else View.VISIBLE
        forget.visibility=if(paired) View.VISIBLE else View.GONE
        primary.text=when { busy->"请在两端核对配对码"; !paired->"发起配对"; enabled->"暂停远程粘贴"; else->"启用远程粘贴" }
        primary.isEnabled=!busy && (enabled || allowed)
        primary.alpha=if(primary.isEnabled) 1f else .45f
        address.isEnabled=!busy
    }
    private fun saveAddress():Boolean {
        val ip=address.text.toString().trim()
        if(!privateIp(ip)) { address.error="请输入电脑的局域网 IPv4 地址";return false }
        prefs.edit().putString("ip",ip).apply()
        return true
    }
    private fun begin() {
        if(!saveAddress()) return
        if (Build.VERSION.SDK_INT>=33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean("asked",false)) {
            prefs.edit().putBoolean("asked",true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),1)
            return
        }
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(address.windowToken,0)
        val ip=address.text.toString().trim()
        busy=true; render()
        Thread {
            val success=try {
                pair(ip,{pairingSocket=it}) { code ->
                    val wait=CountDownLatch(1)
                    var accepted=false
                    runOnUiThread {
                        if(isDestroyed || isFinishing) { wait.countDown();return@runOnUiThread }
                        confirm=AlertDialog.Builder(this).setTitle("核对电脑配对码")
                            .setMessage(code+"\n\n请核对全部字符。仅当电脑也显示相同配对码时，两端分别确认。")
                            .setPositiveButton("一致，配对") { _,_-> accepted=true }
                            .setNegativeButton("拒绝",null)
                            .setOnDismissListener { wait.countDown() }.show()
                    }
                    wait.await(85,TimeUnit.SECONDS) && accepted
                }
                true
            } catch (_:Exception) { false } finally { pairingSocket=null }
            runOnUiThread {
                if(isDestroyed || isFinishing) return@runOnUiThread
                confirm?.dismiss()
                busy=false
                if(success) Remote.start(this)
                render()
                if(!success) {
                    note.text="未完成配对。请检查电脑地址、配对窗口及专用网络防火墙权限，再试一次。"
                }
            }
        }.start()
    }
    override fun onRequestPermissionsResult(code:Int,permissions:Array<out String>,results:IntArray) {
        super.onRequestPermissionsResult(code,permissions,results)
        if(code==1 && !busy && !paired) begin()
    }
}
