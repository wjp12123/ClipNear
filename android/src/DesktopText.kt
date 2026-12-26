package app.clipnear

import java.io.DataInputStream
import java.io.IOException

class DesktopDenied(message:String): IOException(message)

const val IMAGE_LIMIT=20*1024*1024
fun pictureVersion(name:String):Boolean {
    val parts=name.substringBefore('-').split('.')
    if(parts.size!=3 || parts.any { it.toIntOrNull()==null }) return false
    return parts[0].toInt()>0 || parts[1].toInt()>=4
}
sealed class Received {
    class Text(val value:String):Received()
    class Image(val data:ByteArray):Received()
}
fun readContent(input:DataInputStream,images:Boolean):Received {
    val code=input.readUnsignedByte()
    if(code!=11) return Received.Text(readDesktop(input,code))
    if(!images) throw IOException()
    val size=input.readInt()
    if(size !in 1..IMAGE_LIMIT) throw IOException()
    return Received.Image(ByteArray(size).also { input.readFully(it) })
}
fun readDesktop(input:DataInputStream,code:Int=input.readUnsignedByte()):String {
    when(code) {
        1 -> Unit
        2 -> throw DesktopDenied("请先解锁电脑")
        3 -> throw DesktopDenied("未找到可用文字或图片，请检查电脑授权范围")
        4 -> throw DesktopDenied("电脑剪贴板忙，请重试")
        5 -> throw DesktopDenied("电脑拒绝发送受保护的内容")
        6 -> throw DesktopDenied("文字超过 16 KiB")
        7 -> throw DesktopDenied("仅支持单行纯文字")
        8 -> throw DesktopDenied("请在电脑端重新授权")
        9 -> throw DesktopDenied("不支持此图片，请尝试截图")
        10 -> throw DesktopDenied("图片超过 20 MiB 或 2400 万像素")
        else -> throw IOException()
    }
    val len=input.readUnsignedShort()
    if (len !in 1..16384) throw IOException()
    val bytes=ByteArray(len)
    try {
        input.readFully(bytes)
        val text=bytes.decodeToString(throwOnInvalidSequence=true)
        if (text.any { it.isISOControl() || it=='\u2028' || it=='\u2029' }) throw IOException()
        return text
    } finally { bytes.fill(0) }
}