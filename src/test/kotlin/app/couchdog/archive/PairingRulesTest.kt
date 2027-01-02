package app.couchdog.archive

import java.net.InetAddress
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Revision 5's pairing rules (spec §5): who sees the pairing page, and where a pairing's events may go. */
class PairingRulesTest {
    private fun ip(text: String): InetAddress = InetAddress.getByName(text)

    /** This machine: loopback, 192.168.1.5 and fd00::5. */
    private val own = setOf(ip("192.168.1.5"), ip("fd00::5"))

    private fun host(
        allowed: String? = null,
        forwarded: (InetAddress) -> Boolean = { false },
        names: Map<String, List<String>> = mapOf("couchdog.example.com" to listOf("192.168.1.20", "10.0.0.9")),
    ) = EventsHost(
        EventsHost.parseAllowed(allowed),
        forwarded,
        resolve = { h -> names[h]?.map(::ip) ?: listOfNotNull(literal(h)) },
        isOwn = { it.isLoopbackAddress || it in own },
    )

    private fun EventsHost.to(address: String, from: String) = assertIs<EventsHost.Checked.To>(check(address, from), "$address from $from").address
    private fun EventsHost.refused(address: String, from: String) = assertIs<EventsHost.Checked.Refused>(check(address, from), "$address from $from").said

    @Test
    fun `the page is for the household alone`() {
        listOf(
            "127.0.0.1", "::1", "localhost", "10.0.0.5", "172.17.0.1", "192.168.1.20", "169.254.3.4", "fe80::1",
            "fd12:3456::1", "100.64.0.1", "100.101.102.103", "100.127.255.254", "fd7a:115c:a1e0::1", "::ffff:192.168.1.20",
        ).forEach { assertTrue(isHouseholdAddress(it), it) }
        listOf(
            "203.0.113.7", "198.51.100.1", "100.63.255.255", "100.128.0.1", "2001:db8::1", "::ffff:203.0.113.7", "not an address", "",
        ).forEach { assertFalse(isHouseholdAddress(it), it) }
    }

    @Test
    fun `the page for anyone else says where the code is, and isn't it`() {
        val page = refusedPage()
        assertTrue(page.contains("only on your home network"), page)
        assertFalse(page.contains("class=\"code\""), page)
    }

    private val at = java.time.Instant.parse("2026-12-14T20:00:00Z")
    private val whole = Finding(500, ReadState.Read(at), readWhole = true)

    private fun pageOf(movies: Finding = whole, shows: Finding = whole, left: Long = 600, code: String = "042917", paired: Int? = 1) =
        pairingPage(PageState(code, at.plusSeconds(left), paired, movies, shows, 40, now = at))

    @Test
    fun `the code is in the page as text, with a dash, and where to enter it`() {
        val page = pageOf()
        assertTrue(page.contains("data-left=\"600\" data-code=\"042917\">042-917</p>"), page)
        assertTrue(page.contains("user-select:all"), "a click or a double-click chooses it whole")
        assertTrue(page.contains(WHERE))
        assertTrue(page.contains("<p class=\"what\">$WHAT.</p>"))
        assertTrue(page.contains("prefers-color-scheme:dark"))
        assertTrue(page.contains("<dt>Movies</dt><dd>500</dd>"), page)
        assertTrue(page.contains("<dt>Shows</dt><dd>500 (40 episodes)</dd>"), page)
    }

    @Test
    fun `a code about to change says so, and not before`() {
        assertFalse(pageOf(left = 121).contains("New code in"))
        assertTrue(pageOf(left = 120).contains("New code in 2 min"))
        assertTrue(pageOf(left = 5).contains("New code in 1 min"))
    }

    @Test
    fun `while it's first read, the page says how far it has got and what it has found, never 0`() {
        val none = pageOf(movies = Finding(0, ReadState.Never, readWhole = false, progress = 1_200 to 5_000))
        assertTrue(none.contains("<dt>Movies</dt><dd>Finding movies. 1,200 of 5,000 checked.</dd>"), none)
        val some = pageOf(movies = Finding(213, ReadState.Never, readWhole = false, progress = 1_200 to 5_000))
        assertTrue(some.contains("<dd>213<br><span class=\"muted small\">Finding movies. 1,200 of 5,000 checked.</span></dd>"), some)
        // Reading again, it's as it was.
        assertTrue(pageOf(movies = Finding(500, ReadState.Read(at), readWhole = true, progress = 9 to 5_000)).contains("<dt>Movies</dt><dd>500</dd>"))
    }

    @Test
    fun `what it says is escaped`() {
        val page = pageOf(movies = Finding(0, ReadState.Failed(at, "<b>&</b>", null), readWhole = false))
        assertTrue(page.contains("&lt;b&gt;&amp;&lt;/b&gt;"), page)
    }

    @Test
    fun `a read that failed is a sentence that says when it's tried again`() {
        val failed = ReadState.Failed(at, "The Internet Archive is having trouble.", null, retryAt = at.plusSeconds(540))
        val page = pageOf(movies = Finding(0, failed, readWhole = false))
        assertTrue(page.contains("<dd>The Internet Archive is having trouble. Trying again in 9 minutes.</dd>"), page)
        assertTrue(pageOf(movies = Finding(0, failed, readWhole = false, progress = 0 to 5_000)).contains("Trying again now."))
    }

    @Test
    fun `a Couchdog at the address the request came from is paired, and events go to that address`() {
        val h = host()
        assertEquals("http://192.168.1.20:8787", h.to("http://192.168.1.20:8787", "192.168.1.20"))
        // A name that resolves to it: events go to the address checked, with the rest of the address kept.
        assertEquals("http://192.168.1.20:8787/base", h.to("http://couchdog.example.com:8787/base", "192.168.1.20"))
        assertEquals("http://10.0.0.9:8787", h.to("http://couchdog.example.com:8787", "10.0.0.9"))
        assertEquals("https://[fd00:0:0:0:0:0:0:20]:8787", h.to("https://[fd00::20]:8787", "fd00::20"))
    }

    @Test
    fun `another host than the request came from is refused, saying what was named, where it came from, and the setting`() {
        val h = host()
        val said = h.refused("http://192.168.1.30:8787", "192.168.1.20")
        assertTrue(said.contains("192.168.1.30") && said.contains("192.168.1.20") && said.contains("COUCHDOG_ADDRESSES"), said)
        h.refused("http://couchdog.example.com:8787", "192.168.1.21")
        h.refused("http://nowhere.example.com:8787", "192.168.1.20")
        // This machine is another host to a request from elsewhere, and 0.0.0.0 is nobody's address.
        h.refused("http://127.0.0.1:8787", "192.168.1.20")
        h.refused("http://192.168.1.5:8787", "192.168.1.20")
        h.refused("http://0.0.0.0:8787", "127.0.0.1")
        // Where it came from has to be an address.
        h.refused("http://192.168.1.20:8787", "somewhere")
    }

    @Test
    fun `a request from this machine may name any of this machine's own addresses`() {
        val h = host()
        assertEquals("http://127.0.0.1:8787", h.to("http://localhost:8787", "127.0.0.1"))
        assertEquals("http://192.168.1.5:8787", h.to("http://192.168.1.5:8787", "127.0.0.1"))
        assertEquals("http://[fd00:0:0:0:0:0:0:5]:8787", h.to("http://[fd00::5]:8787", "::1"))
        assertEquals("http://127.0.0.1:8787", h.to("http://127.0.0.1:8787", "192.168.1.5"))
        h.refused("http://192.168.1.20:8787", "127.0.0.1")
    }

    @Test
    fun `an IPv4-mapped IPv6 address is its IPv4 address`() {
        val h = host()
        assertEquals("http://192.168.1.20:8787", h.to("http://192.168.1.20:8787", "::ffff:192.168.1.20"))
        assertEquals("http://192.168.1.20:8787", h.to("http://[::ffff:192.168.1.20]:8787", "192.168.1.20"))
        assertEquals("http://192.168.1.20:8787", h.to("http://couchdog.example.com:8787", "::ffff:c0a8:114"))
        h.refused("http://[::ffff:192.168.1.30]:8787", "192.168.1.20")
    }

    @Test
    fun `an address the setting names is paired with from anywhere, whole and as it's named`() {
        val h = host(allowed = "http://couchdog.example.com:8787, https://192.0.2.10:8790")
        assertEquals("http://couchdog.example.com:8787", h.to("http://couchdog.example.com:8787", "203.0.113.7"))
        assertEquals("http://COUCHDOG.example.com:8787/x", h.to("http://COUCHDOG.example.com:8787/x", "10.0.2.2"))
        assertEquals("https://192.0.2.10:8790", h.to("https://192.0.2.10:8790", "10.0.2.2"))
        // Never a host on another port, or another scheme.
        h.refused("http://couchdog.example.com:8788", "203.0.113.7")
        h.refused("https://couchdog.example.com:8787", "203.0.113.7")
        h.refused("http://192.0.2.10:8790", "10.0.2.2")
    }

    @Test
    fun `behind port forwarding, only what the setting names`() {
        val h = host(allowed = "http://192.0.2.10:8787", forwarded = { it == ip("10.0.2.2") })
        val said = h.refused("http://10.0.2.2:8787", "10.0.2.2")
        assertTrue(said.contains("port forwarding") && said.contains("http://192.0.2.10:8787"), said)
        assertEquals("http://192.0.2.10:8787", h.to("http://192.0.2.10:8787", "10.0.2.2"))
        // Anyone else is checked as before.
        assertEquals("http://192.168.1.20:8787", h.to("http://192.168.1.20:8787", "192.168.1.20"))
    }

    @Test
    fun `its settings say when requests come through forwarding`() {
        val gateways = { listOf(ip("10.0.2.2"), ip("fd00::1")) }
        fun forwarded(behind: Boolean?, container: Boolean, from: String = "10.0.2.2") =
            eventsHostFor(testConfig(tempDataDir()).copy(behindForwarding = behind), container, gateways)
                .check("http://${if (':' in from) "[$from]" else from}:8787", from) is EventsHost.Checked.Refused
        assertTrue(forwarded(null, container = true), "in a container, its gateway is the host's forwarding")
        assertTrue(forwarded(null, container = true, from = "fd00::1"), "its IPv6 gateway too")
        assertFalse(forwarded(null, container = false))
        assertTrue(forwarded(true, container = false))
        assertFalse(forwarded(false, container = true))
        assertFalse(forwarded(false, container = true, from = "fd00::1"))
    }

    @Test
    fun `the setting is read whole addresses or not at all`() {
        assertEquals(emptyList(), EventsHost.parseAllowed(null))
        assertEquals(
            listOf(URI("http://192.0.2.10:8787"), URI("https://[2001:db8::1]:8790")),
            Config.fromEnvironment(mapOf("COUCHDOG_ADDRESSES" to " http://192.0.2.10:8787,https://[2001:db8::1]:8790 ")).couchdogAddresses,
        )
        listOf("http://192.0.2.10", "192.0.2.10:8787", "ftp://192.0.2.10:21", "http://:8787").forEach { a ->
            val message = assertFailsWith<ConfigException> { Config.fromEnvironment(mapOf("COUCHDOG_ADDRESSES" to a)) }.message!!
            assertTrue(message.startsWith("COUCHDOG_ADDRESSES"), message)
        }
        assertEquals(true, Config.fromEnvironment(mapOf("BEHIND_FORWARDING" to "on")).behindForwarding)
        assertNull(Config.fromEnvironment(emptyMap()).behindForwarding)
        assertFailsWith<ConfigException> { Config.fromEnvironment(mapOf("BEHIND_FORWARDING" to "maybe")) }
    }

    @Test
    fun `the default gateway is read from the routing table`() {
        val table = listOf(
            "Iface\tDestination\tGateway \tFlags\tRefCnt\tUse\tMetric\tMask\t\tMTU\tWindow\tIRTT",
            "eth0\t0002000A\t00000000\t0001\t0\t0\t0\t00FFFFFF\t0\t0\t0",
            "eth0\t00000000\t0202000A\t0003\t0\t0\t0\t00000000\t0\t0\t0",
        )
        assertEquals(ip("10.0.2.2"), defaultGateway { table })
        assertNull(defaultGateway { table.take(2) })
        assertNull(defaultGateway { emptyList() })
    }

    @Test
    fun `the IPv6 default gateway is read from its routing table, beside the IPv4 one`() {
        val none = "0".repeat(32)
        val table6 = listOf(
            // fd00::/64 on the link: no next hop.
            "fd000000000000000000000000000000 40 $none 00 $none 00000100 00000001 00000000 00000001     eth0",
            // ::/0 by fe80::1, then the same again on another table: one gateway.
            "$none 00 $none 00 fe800000000000000000000000000001 00000400 00000001 00000000 00000003     eth0",
            "$none 00 $none 00 fe800000000000000000000000000001 00000400 00000001 00000000 00000003     eth0",
            // Loopback's unreachable default: no next hop.
            "$none 00 $none 00 $none ffffffff 00000001 00000000 00200200       lo",
        )
        val table = listOf(
            "Iface	Destination	Gateway 	Flags	RefCnt	Use	Metric	Mask		MTU	Window	IRTT",
            "eth0	00000000	0202000A	0003	0	0	0	00000000	0	0	0",
        )
        assertEquals(listOf(ip("fe80::1")), defaultGateway6 { table6 })
        assertEquals(emptyList(), defaultGateway6 { table6.take(1) })
        assertEquals(listOf(ip("10.0.2.2"), ip("fe80::1")), defaultGateways({ table }, { table6 }))
        assertEquals(emptyList(), defaultGateways({ emptyList() }, { emptyList() }))
    }
}

/**
 * Whether a page's [html] shows [code] as text, as the conformance kit reads it (spec §5): tags and spaces may stand
 * between its digits, and what a script or style holds doesn't count.
 */
fun showsCode(html: String, code: String): Boolean {
    val text = html
        .replace(Regex("(?is)<(script|style)\\b.*?</\\1\\s*>"), " ")
        .replace(Regex("<[^>]*>"), "")
        .replace("&nbsp;", " ")
    val spaced = code.toList().joinToString("[\\s\\p{Z}-]*") { Regex.escape("$it") }
    return Regex("(?<!\\d)$spaced(?!\\d)").containsMatchIn(text)
}
