package app.clipnear

import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

data class Release(val code:Int,val version:String,val notes:String,val digest:String)

fun parseRelease(data:ByteArray):Release {
    require(data.size<=2048)
    val lines=data.decodeToString(throwOnInvalidSequence=true).removeSuffix("\n").lines()
    require(lines.size==5)
    val code=lines[0].toInt()
    require(code>0 && lines[1].matches(Regex("[a-zA-Z0-9.-]{1,32}")))
    require(lines[2].isNotBlank() && lines[2].codePointCount(0,lines[2].length)<=300 &&
        lines[2].none { it.isISOControl() })
    require(lines.drop(3).all { it.matches(Regex("[a-fA-F0-9]{64}")) })
    return Release(code,lines[1],lines[2],lines[4])
}

fun checkRelease():Release? {
    val url=URI("https://raw.githubusercontent.com/wjp12123/ClipNear/main/UPDATE.txt").toURL()
    val connection=url.openConnection() as HttpsURLConnection
    try {
        connection.instanceFollowRedirects=false
        connection.connectTimeout=5000
        connection.readTimeout=5000
        connection.useCaches=false
        val status=connection.responseCode
        if(status==404) return null
        require(status==200)
        return connection.inputStream.use { stream ->
            val bytes=ByteArray(2049)
            var size=0
            while(size<bytes.size) {
                val n=stream.read(bytes,size,bytes.size-size)
                if(n<0) break
                size+=n
            }
            parseRelease(bytes.copyOf(size))
        }
    } finally { connection.disconnect() }
}

fun verifyPackage(stream:InputStream,expected:String):Boolean {
    val hash=MessageDigest.getInstance("SHA-256")
    val buffer=ByteArray(8192)
    var size=0
    while(true) {
        val n=stream.read(buffer)
        if(n<0) break
        size+=n
        if(size>16*1024*1024) return false
        hash.update(buffer,0,n)
    }
    return hash.digest().joinToString("") { "%02x".format(it) }.equals(expected,true)
}
