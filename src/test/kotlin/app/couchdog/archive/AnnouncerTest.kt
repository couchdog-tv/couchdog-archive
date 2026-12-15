package app.couchdog.archive

import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AnnouncerTest {
    private val lan = InetAddress.getByName("192.168.1.20")
    private val docker = InetAddress.getByName("172.17.0.2")

    /** An mDNS responder that records what it's asked, and never touches the network. */
    private class FakeMdns(val address: InetAddress, val log: MutableList<String>) : Mdns {
        override fun register(type: String, name: String, port: Int, txt: Map<String, String>) {
            log += "${address.hostAddress} $type $name $port ${txt.toSortedMap()}"
        }

        override fun close() {
            log += "${address.hostAddress} closed"
        }
    }

    private fun announcer(host: String = "0.0.0.0", enabled: Boolean = true, port: Int = 8789, log: MutableList<String> = CopyOnWriteArrayList(), fail: Boolean = false) =
        Announcer(port, host, enabled, addresses = { listOf(lan, docker) }, open = { a -> if (fail) throw java.io.IOException("no multicast") else FakeMdns(a, log) })

    @Test
    fun `the default port is plain HTTP's 8789, and PORT still sets it`() {
        assertEquals(8789, Config.fromEnvironment(emptyMap()).port)
        assertEquals(8790, Config.fromEnvironment(mapOf("PORT" to "8790")).port)
    }

    @Test
    fun `it announces by default only in a container, and ANNOUNCE says otherwise`() {
        assertEquals(null, Config.fromEnvironment(emptyMap()).announce, "unset: decided by where it runs")
        assertEquals(false, Config.fromEnvironment(mapOf("ANNOUNCE" to "off")).announce)
        assertEquals(true, Config.fromEnvironment(mapOf("ANNOUNCE" to "on")).announce)
        assertTrue(inContainer(emptyMap()) { it == "/.dockerenv" })
        assertTrue(inContainer(emptyMap()) { it == "/run/.containerenv" })
        assertTrue(inContainer(mapOf("container" to "podman")) { false })
        assertEquals(false, inContainer(emptyMap()) { false }, "bare metal")
    }

    @Test
    fun `on bare metal, container bridges are skipped`() {
        val nics = listOf(
            Nic(true, false, true, listOf(lan), "eth0"),
            Nic(true, false, true, listOf(docker), "docker0"),
            Nic(true, false, true, listOf(InetAddress.getByName("172.18.0.1")), "br-3f2a"),
            Nic(true, false, true, listOf(InetAddress.getByName("192.168.122.1")), "virbr0"),
            Nic(true, false, true, listOf(InetAddress.getByName("10.88.0.1")), "podman0"),
            Nic(true, false, true, listOf(InetAddress.getByName("10.89.0.1")), "cni-podman1"),
        )
        assertEquals(listOf(lan), lanAddresses(nics, skipBridges = true))
        assertEquals(6, lanAddresses(nics, skipBridges = false).size, "in a container, its eth0 is the bridge, and that's where to announce")
    }

    @Test
    fun `closed before it starts, it announces nothing`() {
        val log = CopyOnWriteArrayList<String>()
        val a = announcer(log = log)
        a.close()
        assertEquals(emptyList(), a.start())
        assertEquals(emptyList(), log.toList())
    }

    @Test
    fun `a failure listing the addresses never stops the connector`() {
        val a = Announcer(8789, "0.0.0.0", true, addresses = { throw java.net.SocketException("no interfaces") }, open = { error("never") })
        assertEquals(emptyList(), a.start())
    }

    @Test
    fun `it announces _couchdog-source on every private address it listens on, with the spec's TXT records`() {
        val log = CopyOnWriteArrayList<String>()
        val a = announcer(log = log)
        assertEquals(listOf(lan, docker), a.start())
        assertEquals(
            listOf(
                "192.168.1.20 _couchdog-source._tcp.local. Internet Archive 8789 {name=Internet Archive, tls=0}",
                "172.17.0.2 _couchdog-source._tcp.local. Internet Archive 8789 {name=Internet Archive, tls=0}",
            ),
            log.toList(),
        )
        a.close()
        assertEquals(setOf("192.168.1.20 closed", "172.17.0.2 closed"), log.drop(2).toSet(), "a goodbye on shutdown, on each at once")
    }

    @Test
    fun `ANNOUNCE=off announces nothing`() {
        val log = CopyOnWriteArrayList<String>()
        assertEquals(emptyList(), announcer(enabled = false, log = log).start())
        assertEquals(emptyList(), log.toList())
    }

    @Test
    fun `a loopback HOST announces nothing, and a given address only there`() {
        val log = CopyOnWriteArrayList<String>()
        assertEquals(emptyList(), announcer(host = "127.0.0.1", log = log).start())
        assertEquals(emptyList(), announcer(host = "localhost", log = log).start())
        assertEquals(emptyList(), log.toList())
        assertEquals(listOf(docker), announcer(host = "172.17.0.2", log = log).start())
        assertEquals(emptyList(), announcer(host = "10.9.9.9", log = log).start(), "not an address it has")
    }

    @Test
    fun `a failure to announce never stops the connector`() {
        assertEquals(emptyList(), announcer(fail = true).start())
    }

    @Test
    fun `only private IPv4 addresses of interfaces that are up and take multicast`() {
        val v6 = InetAddress.getByName("fd00::1")
        val tailnet = InetAddress.getByName("100.101.102.103")
        val public = InetAddress.getByName("8.8.8.8")
        val nics = listOf(
            Nic(up = true, loopback = false, multicast = true, addresses = listOf(lan, v6, tailnet, public)),
            Nic(up = false, loopback = false, multicast = true, addresses = listOf(docker)),
            Nic(up = true, loopback = true, multicast = true, addresses = listOf(InetAddress.getByName("127.0.0.1"))),
            Nic(up = true, loopback = false, multicast = false, addresses = listOf(InetAddress.getByName("10.0.0.5"))),
        )
        assertEquals(listOf(lan), lanAddresses(nics))
    }
}
