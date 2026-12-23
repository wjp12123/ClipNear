package app.clipnear

fun main() {
    val sample="CN2|192.168.1.2,10.0.0.8|"+"ab".repeat(16)+"|"+"cd".repeat(32)
    val invite=checkNotNull(parseInvite(sample))
    check(invite.hosts.size==2 && invite.id.size==16 && invite.pin.size==32)
    val links=listOf("10.0.0.22" to 24)
    check(invite.orderedHosts(links)==listOf("10.0.0.8","192.168.1.2"))
    check(invite.orderedHosts(emptyList())==invite.hosts)
    check(invite.orderedHosts(listOf("10.0.0.128" to 25))==invite.hosts)
    check(invite.orderedHosts(listOf("10.0.0.127" to 25))==invite.hosts.reversed())
    check(invite.orderedHosts(listOf("10.0.0.22" to 0))==invite.hosts)
    for(bad in listOf("127.0.0.1","192.168.1.256","8.8.8.8","10.0.0.1:42","host","10.0.0.1,10.0.0.2,10.0.0.3")){
        check(parseInvite(sample.replace("192.168.1.2",bad))==null)
    }
    for(bad in listOf(sample.dropLast(1),sample+"|",sample.replace("ab","zz"),sample.replace("CN2","CN1"))){
        check(parseInvite(bad)==null)
    }
    check(deviceLabel("测试电脑 (1)","PC")=="测试电脑 (1)")
    for(bad in listOf("a\nb","\u202eABC","", "a".repeat(81))) check(deviceLabel(bad,"PC")=="PC")
    println("PASS invitation validation and device names")
}