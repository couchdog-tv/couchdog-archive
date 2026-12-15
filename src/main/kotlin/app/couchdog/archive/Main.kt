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
import okhttp3.OkHttpClient
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.security.cert.X509Certificate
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
    val config = Config.fromEnvironment()
    val archive = HttpClient(OkHttp) {
        install(HttpTimeout) { requestTimeoutMillis = 60_000; connectTimeoutMillis = 15_000 }
        expectSuccess = false
    }
    val couchdogs = ConcurrentHashMap<String, HttpClient>()
    val connector = Connector(config, archive, { certificate -> couchdogs.getOrPut(certificate ?: "") { couchdogClient(certificate) } })
    val server = embeddedServer(Netty, port = config.port, host = config.host) { connector(connector) }
    server.start(wait = false)
    val port = runBlocking { server.engine.resolvedConnectors().first().port }
    connector.address = "http://${if (config.host == "0.0.0.0") "localhost" else config.host}:$port"
    log.info("${Connector.NAME} connector ${Config.VERSION} at ${connector.address} (instance ${connector.instance}), data in ${config.dataDir.toAbsolutePath()}")
    connector.start(CoroutineScope(SupervisorJob() + Dispatchers.Default))
    // Announced off the main thread (mDNS takes a few seconds), and never in the way of serving.
    val announcer = Announcer(port, config.host, enabled = config.announce ?: inContainer())
    Thread({ runCatching { announcer.start() } }, "announcer").apply { isDaemon = true }.start()
    Runtime.getRuntime().addShutdownHook(Thread {
        announcer.close()
        server.stop(1_000, 5_000)
    })
    Thread.currentThread().join()
}

/** A client for one Couchdog: over HTTPS, it trusts only the certificate Couchdog gave at pairing, by its SHA-256 (§5). */
fun couchdogClient(certificate: String?): HttpClient = HttpClient(OkHttp) {
    install(HttpTimeout) { requestTimeoutMillis = 30_000 }
    expectSuccess = false
    followRedirects = false
    if (certificate != null) {
        engine {
            preconfigured = OkHttpClient.Builder().apply {
                val trust = PinnedTrust(certificate)
                sslSocketFactory(SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory, trust)
                hostnameVerifier { _, _ -> true }
            }.build()
        }
    }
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
