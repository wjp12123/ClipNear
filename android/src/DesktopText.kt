package app.clipnear

import java.io.DataInputStream
import java.io.IOException

class DesktopDenied(message:String): IOException(message)

fun readDesktop(input:DataInputStream):String {
    when(input.readUnsignedByte()) {
        1 -> Unit
        2 -> throw DesktopDenied("请先解锁电脑")
        3 -> throw DesktopDenied("电脑剪贴板没有文字")
        4 -> throw DesktopDenied("电脑剪贴板忙，请重试")
        5 -> throw DesktopDenied("电脑拒绝发送受保护的内容")
        6 -> throw DesktopDenied("文字超过 16 KiB")
        7 -> throw DesktopDenied("仅支持单行纯文字")
        8 -> throw DesktopDenied("请在电脑托盘右键允许手机取文")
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