package app.clipnear

import java.net.Inet4Address
import java.net.NetworkInterface

const val PORT = 43782
private val usbNames=Regex("(rndis|usb|ncm)[0-9]*",RegexOption.IGNORE_CASE)
fun usbName(name:String)=usbNames.matches(name)

data class UsbLink(val name:String,val ip:String,val prefix:Int) {
    private fun number(s:String)=s.split('.').fold(0){ n,octet -> (n shl 8) or octet.toInt() }
    private val mask=-1 shl (32-prefix)
    private val base=number(ip) and mask
    private val end=base or mask.inv()
    val broadcast=(3 downTo 0).joinToString("."){ ((end ushr (8*it)) and 255).toString() }
    fun accepts(host:String):Boolean {
        if(!privateIp(host) || host==ip) return false
        val n=number(host)
        return (n and mask)==base && n!=base && n!=end
    }
    fun acceptsReply(host:String,port:Int,text:String)=port==PORT && text=="ClipNear/1!" && accepts(host)
}

// A tethering downstream can exist even if Android has no default network.
fun usbLink():UsbLink? = runCatching {
    NetworkInterface.getNetworkInterfaces()?.asSequence()?.filter { usbName(it.name) }
        ?.firstNotNullOfOrNull { nic ->
            nic.interfaceAddresses.firstNotNullOfOrNull entry@{ entry ->
                val address=entry.address as? Inet4Address ?: return@entry null
                val ip=address.hostAddress ?: return@entry null
                val prefix=entry.networkPrefixLength.toInt()
                if(privateIp(ip) && prefix in 8..30) UsbLink(nic.name,ip,prefix) else null
            }
        }
}.getOrNull()
