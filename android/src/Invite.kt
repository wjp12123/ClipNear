package app.clipnear

fun privateIp(address: String): Boolean {
    val a = address.split('.').map { part ->
        val number = part.toIntOrNull() ?: return false
        if (number !in 0..255 || number.toString() != part) return false
        number
    }
    return a.size == 4 && (a[0] == 10 || a[0] == 192 && a[1] == 168 ||
        a[0] == 172 && a[1] in 16..31 || a[0] == 169 && a[1] == 254)
}

class Invite(val hosts:List<String>,val id:ByteArray,val pin:ByteArray) {
    fun orderedHosts(links:List<Pair<String,Int>>):List<String> {
        fun ipv4(ip:String)=ip.split('.').fold(0){ value,part -> (value shl 8) or part.toInt() }
        return hosts.distinct().sortedByDescending { host ->
            links.any { (ip,bits) ->
                bits in 1..32 && ((ipv4(ip) xor ipv4(host)) ushr (32-bits))==0
            }
        }
    }
}

fun parseInvite(text:String):Invite? {
    if (text.length>160) return null
    val parts=text.split('|')
    if(parts.size!=4 || parts[0]!="CN2") return null
    val hosts=parts[1].split(',')
    if(hosts.size !in 1..3 || !hosts.all(::privateIp)) return null
    fun hex(value:String,size:Int):ByteArray? {
        if(value.length!=size*2 || value.any { it !in "0123456789abcdef" }) return null
        return ByteArray(size) { value.substring(it*2,it*2+2).toInt(16).toByte() }
    }
    return Invite(hosts,hex(parts[2],16)?:return null,hex(parts[3],32)?:return null)
}

fun deviceLabel(text:String, fallback:String):String =
    text.trim().takeIf { it.isNotEmpty() && it.encodeToByteArray().size<=80 &&
        it.all { c -> c.isLetterOrDigit() || c in " ._-()+" } } ?: fallback
