package app.clipnear

import android.app.KeyguardManager
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.*
import android.provider.Settings
import android.view.*
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal fun Context.unlocked() = getSystemService(PowerManager::class.java)!!.isInteractive &&
    !getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked

private fun failure(code: Int) = byteArrayOf(code.toByte())

private fun Context.readText(image:((android.net.Uri)->Unit)?): ByteArray {
    if (!unlocked()) return failure(2)
    val clip = getSystemService(ClipboardManager::class.java)!!.primaryClip ?: return failure(3)
    if (clip.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true)
        return failure(5)
    if (clip.itemCount != 1) return failure(3)
    val item=clip.getItemAt(0)
    if(image!=null && item.uri!=null && clip.description.hasMimeType("image/*")) {
        image(item.uri)
        return failure(11)
    }
    val text = item.text ?: return failure(3)
    if (text.isEmpty()) return failure(3)
    if (text.length > 16384) return failure(6)
    if (text.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) return failure(7)
    val bytes = text.toString().toByteArray()
    if (bytes.size > 16384) return failure(6)
    return byteArrayOf(1, (bytes.size shr 8).toByte(), bytes.size.toByte()) + bytes
}

// Called only from the authenticated link's worker, never from a clipboard listener.
fun Context.readOnce(image:((android.net.Uri)->Unit)?,stillAllowed: () -> Boolean): ByteArray {
    if (!unlocked()) return failure(2)
    if (!Settings.canDrawOverlays(this)) return failure(4)
    val handler = Handler(Looper.getMainLooper())
    val latch = CountDownLatch(1)
    val deadline = SystemClock.elapsedRealtime() + 1600
    var result = failure(4)
    handler.post {
        if (!stillAllowed() || !unlocked() || SystemClock.elapsedRealtime() >= deadline) {
            latch.countDown()
            return@post
        }
        val wm = getSystemService(WindowManager::class.java)!!
        val density = resources.displayMetrics.density
        var finished = false
        lateinit var badge: TextView
        fun removeBadge() {
            try { wm.removeViewImmediate(badge) } catch (_: IllegalArgumentException) {}
        }
        fun finish(bytes: ByteArray, showResult: Boolean = false) {
            if (finished) return
            finished = true
            result = bytes
            if (showResult) handler.postDelayed({ removeBadge() }, 650)
            else removeBadge()
            latch.countDown()
        }
        badge = object : TextView(this) {
            override fun onWindowFocusChanged(hasFocus: Boolean) {
                super.onWindowFocusChanged(hasFocus)
                if (!hasFocus || finished) return
                post focused@ {
                    if (finished) return@focused
                    if (!hasWindowFocus() || !stillAllowed() || SystemClock.elapsedRealtime() >= deadline) {
                        finish(failure(4))
                    } else {
                        val reply = try { readText(image) } catch (_: RuntimeException) { failure(3) }
                        // Leave the badge visible briefly, without retaining input focus.
                        try {
                            val lp = layoutParams as WindowManager.LayoutParams
                            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            wm.updateViewLayout(this, lp)
                            finish(reply, true)
                        } catch (_: RuntimeException) { finish(reply) }
                    }
                }
            }
        }
        badge.text = "ClipNear  ·  电脑请求粘贴"
        badge.textSize = 14f
        badge.setTextColor(Color.WHITE)
        badge.background = GradientDrawable().apply {
            setColor(Color.rgb(0,108,94)); cornerRadius = density * 18
        }
        val pad = (12 * density).toInt()
        badge.setPadding(2*pad,pad,2*pad,pad)
        val params = WindowManager.LayoutParams(-2,-2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT)
        params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        params.y = (42 * density).toInt()
        try {
            wm.addView(badge,params)
            handler.postDelayed({ finish(failure(4)) }, 1450)
        } catch (_: RuntimeException) { finish(failure(4)) }
    }
    return if (latch.await(1900,TimeUnit.MILLISECONDS)) result else failure(4)
}
