package app.clipnear

import android.app.*
import android.content.*
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.ImageView
import java.io.*
import java.util.UUID

private const val AUTH="app.clipnear.image"
class Photo(val bytes:ByteArray) {
    val info=BitmapFactory.Options().apply { inJustDecodeBounds=true }
    init {
        require(bytes.size in 1..IMAGE_LIMIT)
        BitmapFactory.decodeByteArray(bytes,0,bytes.size,info)
        require(info.outMimeType in listOf("image/png","image/jpeg"))
        require(info.outWidth in 1..12000 && info.outHeight in 1..12000 &&
            info.outWidth.toLong()*info.outHeight<=24_000_000)
    }
    val name="ClipNear-"+System.currentTimeMillis()+if(info.outMimeType=="image/png") ".png" else ".jpg"
    fun preview():android.graphics.Bitmap {
        val options=BitmapFactory.Options()
        while(maxOf(info.outWidth,info.outHeight)/options.inSampleSize.coerceAtLeast(1)>800)
            options.inSampleSize=options.inSampleSize.coerceAtLeast(1)*2
        return requireNotNull(BitmapFactory.decodeByteArray(bytes,0,bytes.size,options))
    }
}
fun Context.loadPhoto(uri:Uri):Photo {
    require(uri.scheme=="content" && uri.authority!=AUTH)
    return checkNotNull(contentResolver.openInputStream(uri)).use { input ->
        val out=ByteArrayOutputStream()
        val buf=ByteArray(65536)
        while(true){
            val n=input.read(buf)
            if(n<0) break
            if(out.size()+n>IMAGE_LIMIT) throw TooLarge()
            out.write(buf,0,n)
        }
        Photo(out.toByteArray())
    }
}
class TooLarge:IOException()

// In-memory, read-only. The clipboard URI stops resolving after five minutes.
class ImageProvider:ContentProvider(){
    companion object {
        private data class Entry(val uri:Uri,val photo:Photo,val expires:Long)
        @Volatile private var item:Entry?=null
        fun recent():Photo?=item?.takeIf { SystemClock.elapsedRealtime()<it.expires }?.photo
        fun copy(c:Context,photo:Photo):Boolean {
            val uri=Uri.parse("content://$AUTH/"+UUID.randomUUID())
            val entry=Entry(uri,photo,SystemClock.elapsedRealtime()+300000)
            val clip=ClipData(ClipDescription("ClipNear",arrayOf(photo.info.outMimeType)).apply {
                extras=PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE",true) }
            },ClipData.Item(uri))
            val old=item
            item=entry
            try { c.getSystemService(ClipboardManager::class.java)!!.setPrimaryClip(clip) }
            catch(_:RuntimeException){ item=old;return false }
            Handler(Looper.getMainLooper()).postDelayed({
                if(item?.uri==uri){item=null;c.sendBroadcast(Intent(Remote.STATE).setPackage(c.packageName))}
            },300000)
            c.sendBroadcast(Intent(Remote.STATE).setPackage(c.packageName))
            return true
        }
    }
    private fun get(uri:Uri)=item?.takeIf { it.uri==uri && SystemClock.elapsedRealtime()<it.expires }?.photo
    override fun onCreate()=true
    override fun getType(uri:Uri)=get(uri)?.info?.outMimeType
    override fun openFile(uri:Uri,mode:String):ParcelFileDescriptor {
        val photo=get(uri) ?: throw FileNotFoundException()
        if(mode!="r" || !requireNotNull(context).unlocked()) throw FileNotFoundException()
        return openPipeHelper(uri,photo.info.outMimeType,null,photo.bytes) { fd,_,_,_,data ->
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(fd).use { it.write(data) } }
        }
    }
    override fun query(uri:Uri,projection:Array<out String>?,selection:String?,args:Array<out String>?,sort:String?):Cursor? {
        val p=get(uri) ?: return null
        val names=projection?.toList() ?: listOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE)
        return MatrixCursor(names.toTypedArray()).apply {
            val row=newRow()
            names.forEach { row.add(when(it){OpenableColumns.DISPLAY_NAME->p.name;OpenableColumns.SIZE->p.bytes.size;else->null}) }
        }
    }
    override fun insert(uri:Uri,v:ContentValues?):Uri?=null
    override fun delete(uri:Uri,s:String?,args:Array<out String>?)=0
    override fun update(uri:Uri,v:ContentValues?,s:String?,args:Array<out String>?)=0
}

fun Activity.savePhoto(photo:Photo) {
    Thread {
        val saved=runCatching {
            val values=ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME,photo.name)
                put(MediaStore.Images.Media.MIME_TYPE,photo.info.outMimeType)
                put(MediaStore.Images.Media.IS_PENDING,1)
            }
            val dest=checkNotNull(contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values))
            try {
                checkNotNull(contentResolver.openOutputStream(dest)).use { it.write(photo.bytes) }
                values.clear(); values.put(MediaStore.Images.Media.IS_PENDING,0)
                check(contentResolver.update(dest,values,null,null)==1)
            } catch(e:Exception){contentResolver.delete(dest,null,null);throw e}
        }
        runOnUiThread { feedback(if(saved.isSuccess) "已保存到相册" else "保存失败，请检查存储空间") }
    }.start()
}

fun Activity.choosePhoto(uri:Uri,done:()->Unit={}) {
    val peer=Remote.imagePeer()
    if(peer==null || !unlocked()){feedback("请先连接 0.4 以上电脑端并解锁手机");done();return}
    Thread {
        val loaded=runCatching { val p=loadPhoto(uri); p to p.preview() }
        runOnUiThread {
            if(isFinishing || isDestroyed) return@runOnUiThread
            val pair=loaded.getOrNull()
            if(pair==null || !unlocked() || peer!==Remote.imagePeer()){
                feedback("请保持连接并选择 PNG/JPEG 单图，最多 20 MiB、2400 万像素");done();return@runOnUiThread
            }
            val (p,bmp)=pair
            val view=ImageView(this).apply { setImageBitmap(bmp);adjustViewBounds=true;maxHeight=(240*resources.displayMetrics.density).toInt() }
            AlertDialog.Builder(this).setTitle("发送给 "+Remote.computer+"？").setView(view)
                .setMessage("${p.info.outWidth} × ${p.info.outHeight} · ${(p.bytes.size+1023)/1024} KiB\n可能包含位置等原图信息。请在 60 秒内用电脑快捷键取图。")
                .setPositiveButton("允许取图一次"){_,_->Remote.offer(this,peer,p)}
                .setNegativeButton("取消",null).setOnDismissListener {done()}.show()
        }
    }.start()
}
class ShareImage:Activity(){
    @Suppress("DEPRECATION")
    override fun onCreate(state:Bundle?){
        super.onCreate(state)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        val uri=intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        if(intent.action!=Intent.ACTION_SEND || intent.type?.startsWith("image/")!=true || uri==null){finish();return}
        choosePhoto(uri){finish()}
    }
}
