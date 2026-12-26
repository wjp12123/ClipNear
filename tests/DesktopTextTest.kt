package app.clipnear

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException

fun main() {
    fun parse(bytes:ByteArray)=readDesktop(DataInputStream(ByteArrayInputStream(bytes)))
    fun frame(text:String):ByteArray {
        val raw=text.encodeToByteArray()
        return byteArrayOf(1,(raw.size shr 8).toByte(),raw.size.toByte())+raw
    }
    for (text in listOf("测试文 🍏","a".repeat(16384))) check(parse(frame(text))==text)
    for (code in 2..8) {
        check(runCatching { parse(byteArrayOf(code.toByte())) }.exceptionOrNull() is DesktopDenied)
    }
    for (bad in listOf(frame(""),frame("a".repeat(16385)),frame("a\nb"),frame("\t"),frame("\u2028"),
        byteArrayOf(1,0,2,65),byteArrayOf(1,0,1,-1),byteArrayOf(9))) {
        check(runCatching { parse(bad) }.exceptionOrNull() is IOException)
    }
    check(pictureVersion("0.4.0-test1") && pictureVersion("1.0.0") && !pictureVersion("0.3.0-test6") && !pictureVersion(""))
    val png=java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGMQUDBoAAABhQDh4sQjNgAAAABJRU5ErkJggg==")
    fun content(bytes:ByteArray,images:Boolean=true)=readContent(DataInputStream(bytes.inputStream()),images)
    val packet=byteArrayOf(11,0,0,0,png.size.toByte())+png
    check((content(packet) as Received.Image).data.contentEquals(png))
    check((content(frame("原文字")) as Received.Text).value=="原文字")
    check(runCatching {content(packet,false)}.isFailure)
    for(bad in listOf(packet.copyOf(6),byteArrayOf(11,-1,-1,-1,-1),byteArrayOf(11,0,0,0,0),
        byteArrayOf(11,1,64,0,1),byteArrayOf(9),byteArrayOf(10))) {
        check(runCatching{content(bad)}.exceptionOrNull() is IOException)
    }
    println("PASS desktop text, image frames, legacy clients, oversize and truncated transfers")
}