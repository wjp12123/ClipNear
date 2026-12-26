package app.clipnear

fun main() {
    val digest="ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    val manifest="10\n0.2.0\n更新说明\n${"0".repeat(64)}\n$digest\n"
    val release=parseRelease(manifest.encodeToByteArray())
    check(release.code==10 && release.version=="0.2.0" && release.notes=="更新说明")
    check(verifyPackage("abc".byteInputStream(),release.digest))
    check(!verifyPackage("abcd".byteInputStream(),release.digest))
    for(invalid in listOf(manifest+"extra",manifest.replace(digest,"bad"),manifest.replace("0.2.0","a/b"),"x".repeat(2049))) {
        check(runCatching { parseRelease(invalid.encodeToByteArray()) }.isFailure)
    }
    fun allowed(app:String="app.clipnear",code:Long=10,version:String="0.2.0",signed:Boolean=true,current:Long=9)=
        matchesUpdate(release,current,"app.clipnear",app,code,version,signed)
    check(allowed() && !allowed(app="other") && !allowed(code=11) && !allowed(version="0.1.0"))
    check(!allowed(signed=false) && !allowed(current=10) && !allowed(current=11))
    fun packet(body:String="abc",size:Int=3):ByteArray {
        val bytes=java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(bytes).use {
            it.writeByte(5); it.writeInt(14); it.writeByte(5); it.writeBytes("0.3.0")
            it.writeInt(size); it.write(java.security.MessageDigest.getInstance("SHA-256").digest("abc".encodeToByteArray()))
            it.writeBytes(body)
        }
        return bytes.toByteArray()
    }
    val metadata=packet("").inputStream()
    val local=checkNotNull(readLocalUpdate(metadata))
    check(local.code==14 && local.version=="0.3.0" && local.digest==digest)
    val out=java.io.ByteArrayOutputStream()
    check(readLocalUpdate(packet().inputStream(),local,out)==local && out.toString()=="abc")
    check(readLocalUpdate(byteArrayOf(8).inputStream())==null)
    for(bad in listOf(packet("ab"),packet("abd"),packet(size=0),packet(size=16777217),
        packet().copyOf(6),byteArrayOf(8),byteArrayOf(0))) {
        check(runCatching { readLocalUpdate(bad.inputStream(),local,out) }.isFailure)
    }
    check(runCatching { readLocalUpdate(packet().inputStream(),local.copy(code=15),out) }.isFailure)
    val source=java.net.URI("https://gitee.com/wjp23/ClipNear/raw/main/ClipNear.apk")
    val raw="https://raw.giteeusercontent.com"+source.rawPath
    check(checkedRedirect(source,raw+"?download=1").host=="raw.giteeusercontent.com")
    for(url in listOf(raw.replace("https:","http:"),raw.replace(".com",".com.invalid"),raw+"x",raw.replace(".com",".com:9000"))) {
        check(runCatching { checkedRedirect(source,url) }.isFailure)
    }
    val copy=java.io.ByteArrayOutputStream()
    check(verifyPackage("abc".byteInputStream(),digest,copy) && copy.toString()=="abc")
    check(!verifyPackage("abcd".byteInputStream(),digest,copy))
    println("PASS update manifest, Gitee redirects, verified downloads and mismatch rejection")
}
