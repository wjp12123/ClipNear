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
    println("PASS update manifest, invalid responses and package integrity")
}
