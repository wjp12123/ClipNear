package app.clipnear

import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

data class Release(val code:Int,val version:String,val notes:String,val digest:String)

fun matchesUpdate(release:Release,current:Long,app:String,candidate:String,code:Long,
                  version:String?,sameSigners:Boolean):Boolean =
    sameSigners && candidate==app && code>current && code==release.code.toLong() && version==release.version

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

// Separate authenticated connections for metadata and the explicitly requested download.
fun readLocalUpdate(stream:InputStream,expected:Release?=null,output:java.io.OutputStream?=null):Release? {
    val input=java.io.DataInputStream(stream)
    when(input.readUnsignedByte()) {
        8 -> { check(expected==null); return null }
        5 -> Unit
        else -> error("Unexpected update response")
    }
    val code=input.readInt()
    val n=input.readUnsignedByte()
    require(code>0 && n in 1..32)
    val version=ByteArray(n).also { input.readFully(it) }.decodeToString()
    require(version.matches(Regex("[a-zA-Z0-9.-]+")))
    val size=input.readInt()
    require(size in 1..16*1024*1024)
    val digest=ByteArray(32).also { input.readFully(it) }.joinToString("") { "%02x".format(it) }
    val release=Release(code,version,"电脑内置安装包 · ${(size+1023)/1024} KiB",digest)
    if(expected!=null) {
        require(release==expected && output!=null)
        require(verifyPackage(input,digest,output,size))
    }
    return release
}

private const val BASE="https://gitee.com/wjp23/ClipNear/raw/main/"

internal fun checkedRedirect(source:URI,location:String):URI {
    val url=source.resolve(location)
    require(url.scheme=="https" && url.host=="raw.giteeusercontent.com" &&
        url.userInfo==null && url.port in listOf(-1,443) && url.rawPath==source.rawPath)
    return url
}

private fun <T> fetch(file:String,read:(InputStream)->T):T? {
    var url=URI(BASE+file)
    repeat(2) { attempt ->
        val connection=url.toURL().openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects=false
            connection.connectTimeout=6000
            connection.readTimeout=15000
            connection.useCaches=false
            when(connection.responseCode) {
                200 -> return connection.inputStream.use(read)
                404 -> return null
                301,302,303,307,308 -> {
                    require(attempt==0)
                    url=checkedRedirect(url,connection.getHeaderField("Location") ?: error("redirect"))
                }
                else -> error("download")
            }
        } finally { connection.disconnect() }
    }
    error("redirect")
}

fun checkRelease():Release?=fetch("UPDATE.txt") { stream ->
    val bytes=ByteArray(2049)
    var size=0
    while(size<bytes.size) {
        val n=stream.read(bytes,size,bytes.size-size)
        if(n<0) break
        size+=n
    }
    parseRelease(bytes.copyOf(size))
}

fun downloadPackage(release:Release,output:java.io.OutputStream) {
    require(fetch("ClipNear.apk") { verifyPackage(it,release.digest,output) }==true)
}

fun verifyPackage(stream:InputStream,expected:String,output:java.io.OutputStream?=null,length:Int?=null):Boolean {
    val hash=MessageDigest.getInstance("SHA-256")
    val buffer=ByteArray(8192)
    var size=0
    while(length==null || size<length) {
        val n=stream.read(buffer,0,minOf(buffer.size,(length ?: Int.MAX_VALUE)-size))
        if(n<0) {
            if(length!=null) return false
            break
        }
        size+=n
        if(size>16*1024*1024) return false
        hash.update(buffer,0,n)
        output?.write(buffer,0,n)
    }
    return hash.digest().joinToString("") { "%02x".format(it) }.equals(expected,true)
}
