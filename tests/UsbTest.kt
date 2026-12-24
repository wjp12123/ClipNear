package app.clipnear

fun main(){
    for(name in listOf("rndis0","usb0","ncm0","rndis","usb1")) check(usbName(name))
    for(name in listOf("wlan0","rmnet_data0","ap0","tun0","eth0","v4-rndis0")) check(!usbName(name))
    val link=UsbLink("rndis0","10.20.30.29",24)
    check(link.broadcast=="10.20.30.255")
    check(link.accepts("10.20.30.166"))
    for(ip in listOf("10.20.30.29","10.20.30.0","10.20.30.255","10.20.31.166","bad","1.2.3.4")) check(!link.accepts(ip))
    val small=UsbLink("usb0","192.168.52.129",26)
    check(small.broadcast=="192.168.52.191" && small.accepts("192.168.52.130"))
    check(!small.accepts("192.168.52.192") && !small.accepts("192.168.52.128"))
    check(small.acceptsReply("192.168.52.170",43782,"ClipNear/1!"))
    check(!small.acceptsReply("192.168.52.170",43781,"ClipNear/1!"))
    check(!small.acceptsReply("192.168.52.200",43782,"ClipNear/1!"))
    check(!small.acceptsReply("192.168.52.170",43782,"other"))
    println("PASS USB interfaces, subnet bounds, broadcasts and discovery filtering")
}
