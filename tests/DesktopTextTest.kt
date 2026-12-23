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
    println("PASS desktop text, seven refusals and eight invalid frames")
}