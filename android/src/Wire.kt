package app.clipnear

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.DataInputStream
import java.io.IOException
import java.net.*
import java.security.*
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.*

const val PORT = 43782
val Context.prefs get() = getSharedPreferences("pair", Context.MODE_PRIVATE)
val Context.paired get() = prefs.contains("peer")
val Context.enabled get() = paired && prefs.getBoolean("enabled", false)

private fun wrappingKey(): SecretKey {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val name = "clipnear-pair"
    (store.getKey(name, null) as? SecretKey)?.let { return it }
    val gen = KeyGenerator.getInstance("AES", "AndroidKeyStore")
    gen.init(KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
    return gen.generateKey()
}

private fun seal(data: ByteArray): String {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, wrappingKey())
    return Base64.encodeToString(cipher.iv + cipher.doFinal(data), Base64.NO_WRAP)
}

fun Context.credentials(): ByteArray {
    val blob = Base64.decode(prefs.getString("peer", null)!!, Base64.NO_WRAP)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(128, blob, 0, 12))
    return cipher.doFinal(blob, 12, blob.size - 12).also { require(it.size == 64) }
}

fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

// No credentials are sent to an unpinned server. Pairing requires a comparison on both screens.
private class Pin(private val expected: ByteArray?) : X509TrustManager {
    override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) {
        throw CertificateException()
    }
    override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException()
        leaf.checkValidity()
        if (expected != null && !MessageDigest.isEqual(expected, digest(leaf.encoded)))
            throw CertificateException("Unexpected peer")
    }
}

fun connect(address: String, pin: ByteArray?, net: Network?, onOpen: (Socket) -> Unit): SSLSocket {
    require(privateIp(address))
    val context = SSLContext.getInstance("TLS")
    context.init(null, arrayOf(Pin(pin)), null)
    val raw = Socket()
    try {
        onOpen(raw)
        net?.bindSocket(raw)
        raw.tcpNoDelay = true
        raw.soTimeout = 6000
        raw.connect(InetSocketAddress(address, PORT), 3500)
        val tls = context.socketFactory.createSocket(raw, address, PORT, true) as SSLSocket
        tls.enabledProtocols = arrayOf("TLSv1.2")
        tls.startHandshake()
        return tls
    } catch (e: Exception) {
        raw.close()
        throw e
    }
}

private fun Context.localLinks():List<Pair<String,Int>> {
    val cm=getSystemService(ConnectivityManager::class.java) ?: return emptyList()
    val net=cm.activeNetwork ?: return emptyList()
    return cm.getLinkProperties(net)?.linkAddresses.orEmpty().mapNotNull {
        if(it.address is Inet4Address) it.address.hostAddress?.let { ip -> ip to it.prefixLength } else null
    }
}

fun Context.pair(address:String, invite:Invite?, onOpen:(Socket)->Unit, approve:(String)->Boolean) {
    // Try other local interfaces only before a pairing request has been sent.
    val connection = if (invite==null) connect(address,null,null,onOpen)
        else invite.orderedHosts(localLinks()).firstNotNullOfOrNull {
            try { connect(it,invite.pin,null,onOpen) } catch (_:IOException) { null }
        } ?: throw IOException()
    connection.use { tls ->
        val der = tls.session.peerCertificates[0].encoded
        val nonce = ByteArray(32).apply { SecureRandom().nextBytes(this) }
        val input = DataInputStream(tls.inputStream)
        val out = tls.outputStream
        out.write(if(invite==null) 1 else 4)
        out.write(nonce)
        if(invite!=null) out.write(invite.id)
        if (input.read() != 7) throw IOException()
        tls.soTimeout = 90000
        val code = digest(der + nonce).take(6).joinToString("") { "%02X".format(it.toInt() and 255) }
        if (!approve(code.chunked(4).joinToString("  "))) throw IOException("cancelled")
        out.write(3)
        val token = ByteArray(32).also { input.readFully(it) }
        val encrypted = seal(digest(der) + token)
        token.fill(0)
        out.write(4)
        if (input.read() != 5) throw IOException()
        check(prefs.edit().putString("peer",encrypted).putString("ip",tls.inetAddress.hostAddress)
            .putBoolean("enabled", true).commit())
    }
}

// Only search after the last known address fails. Responses are untrusted until TLS pinning succeeds.
fun findComputer(net: Network, broadcast: InetAddress): Set<String> {
    val hosts = linkedSetOf<String>()
    DatagramSocket().use { socket ->
        net.bindSocket(socket)
        socket.broadcast = true
        val data = "ClipNear/1?".toByteArray()
        socket.send(DatagramPacket(data, data.size, broadcast, PORT))
        val end = android.os.SystemClock.elapsedRealtime() + 850
        while (hosts.size < 4) {
            val remaining = end - android.os.SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            socket.soTimeout = remaining.toInt()
            val packet = DatagramPacket(ByteArray(32), 32)
            try { socket.receive(packet) } catch (_: SocketTimeoutException) { break }
            val ip = packet.address.hostAddress ?: continue
            if (packet.port == PORT && privateIp(ip) && String(packet.data, 0, packet.length) == "ClipNear/1!")
                hosts.add(ip)
        }
    }
    return hosts
}
