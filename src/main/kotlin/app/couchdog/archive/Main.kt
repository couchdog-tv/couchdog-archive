package app.couchdog.archive

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import app.couchdog.archive.update.Launcher
import app.couchdog.archive.update.Releases
import app.couchdog.archive.update.SelfUpdate
import okhttp3.OkHttpClient
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

fun main() {
    val log = LoggerFactory.getLogger("main")
    try {
        run(log)
    } catch (e: ConfigException) {
        log.error("Can't start: ${e.message}")
        kotlin.system.exitProcess(2)
    } catch (e: StateException) {
        log.error("Can't start: ${e.message}")
        kotlin.system.exitProcess(2)
    }
}

private fun run(log: org.slf4j.Logger) {
    val env = Config.withFile(System.getenv())
    val config = Config.fromEnvironment(env)
    val archive = archiveClient()
    val couchdogs = ConcurrentHashMap<String, HttpClient>()
    // Its own updates (spec §9): under the launcher (the image's entrypoint) it updates itself, Couchdog saying when once
    // it's paired; run from source, it only says where it stands. Fetching a bundle has no overall limit, only one on
    // waiting for bytes.
    val launcher = Launcher.fromEnv(env)
    val fetching = HttpClient(OkHttp) { install(HttpTimeout) { connectTimeoutMillis = 30_000; socketTimeoutMillis = 60_000 } }
    val releases = Releases(fetching, Config.VERSION, Config.CODE ?: launcher?.appCode, { config.releaseCheck }, listUrl = env["LAUNCHER_RELEASES"])
    lateinit var connector: Connector
    // Hosted, no household's Couchdog may restart it for everyone: whoever runs it updates it.
    val selfUpdate = SelfUpdate(fetching, releases, launcher, paired = { connector.pairings.count > 0 }, looking = { config.releaseCheck })
        .takeUnless { config.hosted }
    connector = Connector(config, archive, { certificate -> couchdogs.getOrPut(certificate ?: "") { couchdogClient(certificate) } }, wikidataHttp = wikidataClient(), selfUpdate = selfUpdate)
    val server = embeddedServer(Netty, port = config.port, host = config.host) { connector(connector) }
    server.start(wait = false)
    val port = runBlocking { server.engine.resolvedConnectors().first().port }
    connector.address = "http://${if (config.host == "0.0.0.0") "localhost" else config.host}:$port"
    if (config.keptOldPort) {
        log.info("Listening on ${Config.OLD_PORT}, where Couchdog paired with it: the default is now ${Config().port}. To move, set PORT=${Config().port} and pair again, or keep it with PORT=${Config.OLD_PORT}")
    }
    log.info("${Connector.NAME} connector ${Config.VERSION} at ${connector.address} (instance ${connector.instance}), data in ${config.dataDir.toAbsolutePath()}")
    val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    connector.start(background)
    if (config.hosted) log.info("Hosted: each visitor of its page gets a code of their own, and Couchdog reads its events")
    if (selfUpdate?.canUpdateItself == true) log.info("It updates itself (code ${releases.code}, runtime ${launcher?.runtime}${if (launcher?.onTrial == true) ", on trial" else ""})")
    if (selfUpdate != null) {
        releases.start(background)
        selfUpdate.start(background)
    }
    // Announced off the main thread (mDNS takes a few seconds), and never in the way of serving.
    val announcer = Announcer(port, config.host, enabled = config.announce ?: (inContainer() && !config.hosted))
    Thread({ runCatching { announcer.start() } }, "announcer").apply { isDaemon = true }.start()
    Runtime.getRuntime().addShutdownHook(Thread {
        announcer.close()
        server.stop(1_000, 5_000)
    })
    stopWithInput(env)
    Thread.currentThread().join()
}

/**
 * On Windows the launcher can't send a signal: it asks the connector to stop by closing its input (`LAUNCHER_STOP=stdin`),
 * which also closes however the launcher ends.
 */
private fun stopWithInput(env: Map<String, String>) {
    if (env["LAUNCHER_STOP"] != "stdin") return
    Thread({
        try {
            while (System.`in`.read() != -1) Unit
        } catch (_: java.io.IOException) {
            // Gone: the same.
        }
        kotlin.system.exitProcess(0)
    }, "stop-with-input").apply { isDaemon = true }.start()
}

/** How long the Archive gets to answer: a later page of its search often takes 10 to 15 seconds. */
val ARCHIVE_ANSWERS_WITHIN: Duration = Duration.ofSeconds(60)

/** How long Wikidata gets: a title it doesn't name in time waits for the next read. */
val WIKIDATA_ANSWERS_WITHIN: Duration = Duration.ofSeconds(10)

/** The client for the Archive. */
fun archiveClient(okHttp: OkHttpClient = OkHttpClient(), within: Duration = ARCHIVE_ANSWERS_WITHIN): HttpClient =
    client(okHttp, within, connect = Duration.ofSeconds(15))

fun wikidataClient(okHttp: OkHttpClient = OkHttpClient()): HttpClient = client(okHttp, WIKIDATA_ANSWERS_WITHIN)

/** A client for one Couchdog: over HTTPS, it trusts only the certificate Couchdog gave at pairing, by its SHA-256 (§5). */
fun couchdogClient(certificate: String?, okHttp: OkHttpClient = OkHttpClient()): HttpClient {
    val pinned = if (certificate == null) okHttp else okHttp.newBuilder().apply {
        val trust = PinnedTrust(certificate)
        sslSocketFactory(SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory, trust)
        hostnameVerifier { _, _ -> true }
    }.build()
    return client(pinned, within = Duration.ofSeconds(30), redirects = false)
}

/**
 * A client that waits [within] for an answer. Both limits are needed: the request's alone leaves OkHttp's own, which
 * gives up after 10 seconds without a byte.
 */
private fun client(okHttp: OkHttpClient, within: Duration, connect: Duration? = null, redirects: Boolean = true) = HttpClient(OkHttp) {
    install(HttpTimeout) {
        requestTimeoutMillis = within.toMillis()
        socketTimeoutMillis = within.toMillis()
        connect?.let { connectTimeoutMillis = it.toMillis() }
    }
    expectSuccess = false
    followRedirects = redirects
    engine { preconfigured = okHttp }
}

/** Trusts a server whose certificate's SHA-256 is [pin], whatever name it was made for or who signed it. */
class PinnedTrust(private val pin: String) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) {
        val seen = MessageDigest.getInstance("SHA-256").digest(chain.first().encoded).joinToString("") { "%02x".format(it) }
        if (!seen.equals(pin, ignoreCase = true)) throw java.security.cert.CertificateException("Couchdog's certificate isn't the one it paired with")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String?) = throw java.security.cert.CertificateException("Not a server")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
