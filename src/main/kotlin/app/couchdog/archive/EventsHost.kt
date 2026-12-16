package app.couchdog.archive

import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URI

/**
 * Where a pairing may send its events (spec §5, revision 5, "Events go back only to the Couchdog that paired"):
 *
 * - an address [allowed] names whole (scheme, host and port), as it's named;
 * - otherwise, `couchdog.address`'s host must be the address the request came from, or a name that resolves to it; a
 *   request from this machine may name any of this machine's own addresses. Events then go to the address checked,
 *   never to the name looked up again;
 * - a request that came through port forwarding ([forwarded]) says nothing of who sent it, so only [allowed] is taken.
 *
 * An IPv4-mapped IPv6 address is its IPv4 address throughout.
 */
class EventsHost(
    /** `COUCHDOG_ADDRESSES`: Couchdog addresses that may be paired with wherever the request came from. */
    private val allowed: List<URI> = emptyList(),
    /** Whether a request from this address came through port forwarding or a proxy (`BEHIND_FORWARDING`). */
    private val forwarded: (InetAddress) -> Boolean = { false },
    private val resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    private val isOwn: (InetAddress) -> Boolean = ::isThisMachine,
) {
    sealed interface Checked {
        /** Paired: events go to [address]. */
        data class To(val address: String) : Checked

        /** Refused, `bad_request`, with [said]. */
        data class Refused(val said: String) : Checked
    }

    /** Checks [address] (`couchdog.address`, already an http or https address with a host) for a request from [from]. */
    fun check(address: String, from: String): Checked {
        val named = URI(address)
        val host = named.host.removeSurrounding("[", "]")
        if (allowed.any { sameOrigin(it, named) }) return Checked.To(address)
        val came = literal(from)
        val setting = "Couchdog addresses allowed by COUCHDOG_ADDRESSES: ${allowed.joinToString { it.toString() }.ifEmpty { "none" }}"
        if (came == null) return Checked.Refused("Can't tell where this request came from ($from). $setting")
        if (forwarded(came)) {
            return Checked.Refused(
                "couchdog.address names $address, and this request came through port forwarding (from ${came.hostAddress}), " +
                    "which says nothing of who sent it, so only an address the connector's settings allow is taken. $setting",
            )
        }
        val resolved = runCatching { resolve(host) }.getOrDefault(emptyList()).map(::unmapped)
        val checked = resolved.firstOrNull { it == came } ?: if (isOwn(came)) resolved.firstOrNull(isOwn) else null
        if (checked == null) {
            return Checked.Refused(
                "couchdog.address names $host, and this request came from ${came.hostAddress}: events go back only to the " +
                    "Couchdog that paired, so name the address the request comes from, or allow the address in COUCHDOG_ADDRESSES. $setting",
            )
        }
        val ip = checked.hostAddress.substringBefore('%').let { if (checked is Inet6Address) "[$it]" else it }
        return Checked.To(URI(named.scheme, named.userInfo, ip, named.port, named.path, named.query, named.fragment).toString())
    }

    companion object {
        /** `COUCHDOG_ADDRESSES`: whole http or https addresses with a host and port, apart by commas or spaces; one that isn't stops startup. */
        fun parseAllowed(raw: String?): List<URI> = raw.orEmpty().split(',', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }.map { a ->
            val uri = runCatching { URI(a) }.getOrNull()
            val scheme = uri?.scheme?.lowercase()
            if (uri == null || (scheme != "http" && scheme != "https") || uri.host == null) {
                throw ConfigException("COUCHDOG_ADDRESSES must list http or https addresses with a host, such as http://192.0.2.10:8787, not \"$a\"")
            }
            if (uri.port == -1) throw ConfigException("COUCHDOG_ADDRESSES names each address with its port, such as $a:8787, not \"$a\"")
            uri
        }
    }
}

/** Whether [a] and [b] are the same scheme, host and port (a default port written or not, an IP literal however it's written). */
fun sameOrigin(a: URI, b: URI): Boolean {
    fun port(u: URI) = if (u.port != -1) u.port else if (u.scheme.equals("https", ignoreCase = true)) 443 else 80
    fun host(u: URI) = u.host.removeSurrounding("[", "]").let { h -> literal(h)?.hostAddress ?: h.lowercase() }
    return a.scheme.equals(b.scheme, ignoreCase = true) && port(a) == port(b) && host(a) == host(b)
}

/** [text] as an address when it's an IP literal (never looked up), its IPv4 address when it's IPv4-mapped; else null. */
fun literal(text: String): InetAddress? {
    val t = text.trim().removeSurrounding("[", "]")
    val ipLike = t.isNotEmpty() && (t.contains(':') || t.all { it.isDigit() || it == '.' })
    return if (ipLike) runCatching { unmapped(InetAddress.getByName(t)) }.getOrNull()
    else if (t.equals("localhost", ignoreCase = true)) InetAddress.getLoopbackAddress() else null
}

/** An IPv4-mapped IPv6 address (`::ffff:192.0.2.5`) as its IPv4 address; any other as it is. */
fun unmapped(a: InetAddress): InetAddress {
    val b = a.address
    if (a !is Inet6Address || b.size != 16) return a
    val mapped = (0 until 10).all { b[it].toInt() == 0 } && b[10].toInt() and 0xFF == 0xFF && b[11].toInt() and 0xFF == 0xFF
    return if (mapped) Inet4Address.getByAddress(b.copyOfRange(12, 16)) else a
}

/** Whether [address] is this machine's: loopback, or an address of one of its network interfaces. */
fun isThisMachine(address: InetAddress): Boolean =
    address.isLoopbackAddress || runCatching { NetworkInterface.getByInetAddress(address) != null }.getOrDefault(false)

/**
 * Whether [address] is the household's (spec §5): this machine, a private network (RFC 1918, link-local, IPv6 unique
 * local) or a tailnet (100.64.0.0/10, and Tailscale's IPv6 fd7a:115c:a1e0::/48, inside the unique local range).
 */
fun isHouseholdAddress(address: InetAddress): Boolean {
    val ip = unmapped(address)
    if (ip.isLoopbackAddress || ip.isSiteLocalAddress || ip.isLinkLocalAddress) return true
    val b = ip.address
    return when (b.size) {
        4 -> (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64
        16 -> (b[0].toInt() and 0xFE) == 0xFC
        else -> false
    }
}

/**
 * The network [address] counts as for limits: an IPv6 address's /64 (what one household or one server is given), an
 * IPv4 address itself; [wide], the network one party is given, an IPv6 address's /48 and an IPv4 address's /24. Text
 * that isn't an address, as it is.
 */
fun addressBucket(address: String, wide: Boolean = false): String {
    val ip = literal(address) ?: return address
    val bytes = if (ip is Inet6Address) (if (wide) 6 else 8) else (if (wide) 3 else 4)
    val prefix = ip.address.copyOfRange(0, bytes).joinToString(if (ip is Inet6Address) "" else ".") { if (ip is Inet6Address) "%02x".format(it) else "${it.toInt() and 0xFF}" }
    return "$prefix/${bytes * 8}"
}

/**
 * Where a request came from, and over which scheme: from the last `X-Forwarded-For` and `X-Forwarded-Proto` entries
 * (the ones the proxy added) only when [trusted] and the connection itself is from this machine or a private network,
 * where a proxy beside it is; else the connection's own.
 */
fun forwardedFrom(peer: String, scheme: String, forwardedFor: String?, forwardedProto: String?, trusted: Boolean): Pair<String, String> {
    if (!trusted || !isHouseholdAddress(peer)) return peer to scheme
    val from = forwardedFor?.split(',')?.lastOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: peer
    val proto = forwardedProto?.split(',')?.lastOrNull()?.trim()?.lowercase()?.takeIf { it == "http" || it == "https" } ?: scheme
    return from to proto
}

/** [isHouseholdAddress] for a request's remote address as text; false when it isn't an address. */
fun isHouseholdAddress(address: String): Boolean = literal(address)?.let(::isHouseholdAddress) ?: false

/** Lines of a file under `/proc`, or none where it can't be read (not Linux). */
private fun procLines(path: String): List<String> = File(path).takeIf { it.canRead() }?.readLines().orEmpty()

/**
 * This machine's default gateways, IPv4 and IPv6, from Linux's routing tables; none elsewhere. In a container, a request
 * from one came through the host's port forwarding (a published port, or a rootless container's forwarding, which
 * shows every request as from its gateway).
 */
fun defaultGateways(
    routes: () -> List<String> = { procLines("/proc/net/route") },
    routes6: () -> List<String> = { procLines("/proc/net/ipv6_route") },
): List<InetAddress> = listOfNotNull(defaultGateway(routes)) + defaultGateway6(routes6)

private val WHITESPACE = Regex("\\s+")

/** The default IPv4 gateway in `/proc/net/route`'s text: the route to 0.0.0.0 with a gateway. */
fun defaultGateway(routes: () -> List<String>): InetAddress? =
    runCatching { routes() }.getOrDefault(emptyList()).drop(1).map { it.trim().split(WHITESPACE) }
        .firstOrNull { it.size > 2 && it[1] == "00000000" && it[2] != "00000000" }
        ?.let { f ->
            // Little-endian hex: 0102A8C0 is 192.168.2.1.
            val n = f[2].toLongOrNull(16) ?: return@let null
            InetAddress.getByAddress(byteArrayOf(n.toByte(), (n shr 8).toByte(), (n shr 16).toByte(), (n shr 24).toByte()))
        }

/**
 * The default IPv6 gateways in `/proc/net/ipv6_route`'s text: routes to `::/0` with a next hop. Each line is the
 * destination, its prefix length, the source and its prefix length, then the next hop, all in hex.
 */
fun defaultGateway6(routes: () -> List<String>): List<InetAddress> {
    val none = "0".repeat(32)
    return runCatching { routes() }.getOrDefault(emptyList()).map { it.trim().split(WHITESPACE) }
        .filter { it.size > 4 && it[0] == none && it[1] == "00" && it[4] != none && it[4].length == 32 }
        .mapNotNull { f -> runCatching { InetAddress.getByAddress(f[4].chunked(2).map { it.toInt(16).toByte() }.toByteArray()) }.getOrNull() }
        .distinct()
}
