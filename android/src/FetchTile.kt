package app.clipnear

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import android.service.quicksettings.TileService
import android.widget.Toast

class FetchTile : TileService() {
    override fun onClick() {
        super.onClick()
        if (isLocked) return feedback("请解锁后再取电脑文字")
        Remote.fetch(this)
    }
}

fun Context.feedback(text:String) = Toast.makeText(this,text,Toast.LENGTH_SHORT).show()

fun Context.copyDesktop(text:String):Boolean {
    val clip=ClipData.newPlainText("ClipNear",text)
    clip.description.extras=PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE",true) }
    try {
        getSystemService(ClipboardManager::class.java)!!.setPrimaryClip(clip)
        feedback("已复制电脑文字")
        return true
    } catch (_: RuntimeException) {
        feedback("无法写入剪贴板，请在 ClipNear 内重试")
        return false
    }
}