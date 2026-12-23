@file:Suppress("DEPRECATION")
package app.clipnear

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.ImageFormat
import android.hardware.Camera
import android.os.Bundle
import android.view.*
import android.widget.*
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executors

class Scan:Activity(), SurfaceHolder.Callback {
    private lateinit var preview:SurfaceView
    private lateinit var hint:TextView
    private var camera:Camera?=null
    private val decoder=Executors.newSingleThreadExecutor()
    private var resumed=false

    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE,WindowManager.LayoutParams.FLAG_SECURE)
        preview=SurfaceView(this)
        preview.holder.addCallback(this)
        hint=TextView(this).apply {
            text="对准电脑上的 ClipNear 二维码\n扫码仅在本机处理，返回可手动输入地址"
            setTextColor(Color.WHITE); setBackgroundColor(0xe0243636.toInt())
            textSize=16f; gravity=Gravity.CENTER; setPadding(20,48,20,90)
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(preview,FrameLayout.LayoutParams(-1,-1,Gravity.CENTER))
            addView(hint,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
        })
    }
    override fun onResume(){super.onResume(); resumed=true; open()}
    override fun onPause(){resumed=false; close(); super.onPause()}
    override fun onDestroy(){decoder.shutdownNow();super.onDestroy()}
    override fun surfaceCreated(holder:SurfaceHolder){open()}
    override fun surfaceChanged(holder:SurfaceHolder,format:Int,width:Int,height:Int){}
    override fun surfaceDestroyed(holder:SurfaceHolder){close()}
    private fun close(){
        val c=camera
        camera=null
        c?.release()
    }
    private fun open(){
        if(!resumed || camera!=null || !preview.holder.surface.isValid) return
        try {
            val c=Camera.open() ?: error("No camera")
            camera=c
            val p=c.parameters
            val size=p.supportedPreviewSizes.minBy { kotlin.math.abs(it.width-960)+kotlin.math.abs(it.height-720) }
            p.setPreviewSize(size.width,size.height)
            p.previewFormat=ImageFormat.NV21
            if(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE in p.supportedFocusModes)
                p.focusMode=Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
            c.parameters=p
            val display=resources.displayMetrics
            val w=minOf(display.widthPixels,display.heightPixels*size.height/size.width)
            preview.layoutParams=FrameLayout.LayoutParams(w,w*size.width/size.height,Gravity.CENTER)
            c.setDisplayOrientation(90)
            c.setErrorCallback { _,failed ->
                if (failed===camera) {
                    close()
                    hint.text="相机已断开，请返回重试或手动输入地址"
                }
            }
            c.setPreviewDisplay(preview.holder)
            c.startPreview()
            next(c,size.width,size.height)
        } catch (_:Exception) {
            close()
            hint.text="相机不可用，请返回并手动输入电脑地址"
        }
    }
    private fun next(c:Camera,w:Int,h:Int){
        if(c!==camera || isFinishing) return
        c.setOneShotPreviewCallback { bytes,_ ->
            if(c!==camera || bytes==null) return@setOneShotPreviewCallback
            decoder.execute {
                val raw=try {
                    val plane=PlanarYUVLuminanceSource(bytes,w,h,0,0,w,h,false)
                    QRCodeReader().decode(BinaryBitmap(HybridBinarizer(plane))).text
                } catch (_:ReaderException){null} catch (_:RuntimeException){null}
                runOnUiThread {
                    if(c!==camera || isFinishing) return@runOnUiThread
                    if(raw!=null && parseInvite(raw)!=null){
                        setResult(RESULT_OK,Intent().putExtra("invite",raw))
                        finish()
                    } else {
                        if(raw!=null) hint.text="请扫描 ClipNear 的配对二维码"
                        preview.postDelayed({
                            try { next(c,w,h) }
                            catch (_:RuntimeException) {
                                close()
                                hint.text="相机不可用，请返回并手动输入电脑地址"
                            }
                        },150)
                    }
                }
            }
        }
    }
}