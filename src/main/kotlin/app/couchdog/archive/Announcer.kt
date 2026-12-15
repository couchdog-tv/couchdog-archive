package app.couchdog.archive

import org.slf4j.LoggerFactory
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

/** An mDNS responder on one address: registers services there, and says goodbye when closed. */
interface Mdns : AutoCloseable {
    fun register(type: String, name: String, port: Int, txt: Map<String, String>)
}

/** JmDNS on [address]. */
fun jmdnsOn(address: InetAddress): Mdns {
    val jmdns = JmDNS.create(address, null)
    return object : Mdns {
        override fun register(type: String, name: String, port: Int, txt: Map<String, String>) =
            jmdns.registerService(ServiceInfo.create(type, name, port, 0, 0, txt))

        override fun close() {
            jmdns.unregisterAllServices()
            jmdns.close()
        }
    }
}

/**
 * Whether it runs in a container: Docker's `/.dockerenv`, Podman's `/run/.containerenv`, or the `container` variable
 * systemd and Podman set.
 */
fun inContainer(env: Map<String, String> = System.getenv(), exists: (String) -> Boolean = { File(it).exists() }): Boolean =
    exists("/.dockerenv") || exists("/run/.containerenv") || !env["container"].isNullOrBlank()

/**
 * Announces the connector by mDNS/DNS-SD (spec §5, "Finding connectors"): `_couchdog-source._tcp` at its port, with TXT
 * `name` (its handshake's name) and `tls=0` (plain HTTP).
 *
 * Today's Couchdog finds connectors by knocking (on its own machine and its containers' network), not by this; the
 * announcement is for finders that follow the spec more widely. So it's on by default only in a container, where
 * multicast stays on the container's network; on bare metal it would tell the whole LAN of a plain-HTTP pairing
 * endpoint, so there it's off unless `ANNOUNCE=on`, and never on a bridge (docker0, br-*, virbr*, cni-*, podman*).
 *
 * Announced on each private IPv4 address (10/8, 172.16/12, 192.168/16) of an interface that's up, not loopback and takes
 * multicast, and only where the server listens: all of them for `HOST` `0.0.0.0`, the one given otherwise, none for a
 * loopback `HOST`. A failure is logged once (the rest at debug) and never stops the connector.
 */
class Announcer(
    private val port: Int,
    private val host: String,
    private val enabled: Boolean,
    private val name: String = Connector.NAME,
    private val addresses: () -> List<InetAddress> = { machineLanAddresses(skipBridges = !inContainer()) },
    private val open: (InetAddress) -> Mdns = ::jmdnsOn,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger("announcer")
    private val announcing = mutableListOf<Mdns>()
    @Volatile private var closed = false
    private var failed = false

    /** Where it would announce now: the private addresses the server listens on. */
    fun where(): List<InetAddress> {
        if (!enabled) return emptyList()
        val all = addresses()
        val listening = host.trim()
        return when {
            listening.isEmpty() || listening == "0.0.0.0" || listening == "::" || listening == "[::]" -> all
            else -> {
                val bound = runCatching { InetAddress.getByName(listening) }.getOrNull() ?: return emptyList()
                if (bound.isLoopbackAddress) emptyList() else all.filter { it == bound }
            }
        }
    }

    /** Starts announcing; takes a few seconds (mDNS first checks the name isn't taken), so it's run off the main thread. */
    fun start(): List<InetAddress> {
        if (!enabled) {
            log.info("Not announced on the network (on by default only in a container; ANNOUNCE=on to announce)")
            return emptyList()
        }
        val found = try {
            where()
        } catch (e: Exception) {
            fail("Can't list this machine's network addresses", e)
            return emptyList()
        }
        if (found.isEmpty()) {
            log.info("No private network address to announce the connector on (HOST=$host)")
            return emptyList()
        }
        val announced = mutableListOf<InetAddress>()
        for (address in found) {
            if (closed) break
            try {
                val mdns = open(address)
                synchronized(this) {
                    if (closed) return announced.also { mdns.close() }
                    announcing += mdns
                }
                mdns.register(SERVICE_TYPE, name, port, txt())
                announced += address
                log.info("Announced on ${address.hostAddress} as \"$name\" ($SERVICE_TYPE, port $port)")
            } catch (e: Exception) {
                fail("Can't announce the connector on ${address.hostAddress}", e)
            }
        }
        return announced
    }

    /** The TXT records (spec §5): its handshake's name, and that the port is plain HTTP. */
    fun txt(): Map<String, String> = mapOf("name" to name, "tls" to "0")

    /** The first failure is a warning, the rest at debug; none once closing, when failing is expected. */
    private fun fail(what: String, e: Exception) {
        if (closed) return
        val words = "$what: ${e.message ?: e::class.simpleName}"
        if (failed) {
            log.debug(words)
            return
        }
        failed = true
        log.warn("$words. The connector goes on; Couchdog can still be given its address.")
    }

    /** Says goodbye on each address at once, so Couchdog drops it straight away, and stops. */
    override fun close() {
        val stopping = synchronized(this) {
            closed = true
            announcing.toList().also { announcing.clear() }
        }
        stopping.map { mdns -> Thread { runCatching { mdns.close() } }.apply { isDaemon = true; start() } }.forEach { it.join(CLOSE_WAIT_MS) }
    }

    companion object {
        const val SERVICE_TYPE = "_couchdog-source._tcp.local."
        private const val CLOSE_WAIT_MS = 5_000L
    }
}

/** What [lanAddresses] looks at of a network interface. */
data class Nic(val up: Boolean, val loopback: Boolean, val multicast: Boolean, val addresses: List<InetAddress>, val name: String = "")

/** [lanAddresses] of this machine's network interfaces now. */
fun machineLanAddresses(skipBridges: Boolean): List<InetAddress> = lanAddresses(
    NetworkInterface.networkInterfaces().toList().map { Nic(it.isUp, it.isLoopback, it.supportsMulticast(), it.inetAddresses.toList(), it.name) },
    skipBridges,
)

/** Container bridges on a host: announcing there reaches only containers, never the household's network. */
private val bridge = Regex("^(docker\\d*|br-.*|virbr\\d*.*|cni.*|podman\\d*)$")

/**
 * The addresses a home network could reach this machine at: the private IPv4 addresses (10/8, 172.16/12, 192.168/16)
 * of interfaces that are up and take multicast, and with [skipBridges], not a container bridge. Not loopback, IPv6, or
 * a tailnet's 100.64/10, where mDNS doesn't go.
 */
fun lanAddresses(nics: List<Nic>, skipBridges: Boolean = false): List<InetAddress> = nics
    .filter { it.up && !it.loopback && it.multicast && !(skipBridges && bridge.matches(it.name)) }
    .flatMap { it.addresses }
    .filter { it is Inet4Address && it.isSiteLocalAddress }
