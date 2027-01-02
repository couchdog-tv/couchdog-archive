package app.couchdog.archive

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import app.couchdog.archive.update.SelfUpdate
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("routes")

/** The connector's HTTP side: the handshake, pairing, its own page, and the calls under `/couchdog/v1/sources/{sourceId}/` (§6). */
fun Application.connector(c: Connector) {
    val hosted = c.config.hosted
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            // Hosted, a path says what someone played, so it isn't logged.
            log.error(if (hosted) "A ${call.request.httpMethod.value} request failed" else "${call.request.httpMethod.value} ${call.request.path()} failed", cause)
            call.reply(Reply.error(503, "not_ready", "Something went wrong in the connector"))
        }
    }
    routing {
        // Its pairing page (§5): the code for the household (this machine, a private network or a tailnet), never for
        // anyone else; hosted, each visitor's own code, for anyone.
        get("/") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            // Never inside another site's page: framed, a visitor's code could be made (and their count spent) unseen.
            call.response.header("Content-Security-Policy", "frame-ancestors 'none'")
            call.response.header("X-Frame-Options", "DENY")
            if (hosted && call.request.header(PAGE_UPDATE) != null) call.visitorUpdate(c)
            else if (hosted && !call.isVisit()) call.respondText(notAVisitPage(), ContentType.Text.Html)
            else if (hosted) call.visitorPage(c)
            else if (isHouseholdAddress(call.request.local.remoteAddress)) call.respondText(pairingPage(c.pageState()), ContentType.Text.Html)
            else call.respondText(refusedPage(), ContentType.Text.Html, HttpStatusCode.Forbidden)
        }
        get("/couchdog/source") { call.reply(Reply.ok(c.handshake())) }
        // The launcher's health check (Dockerfile): this build's own code, so a version on trial is proved only by itself
        // answering, never by another program on the port.
        get("/health") { call.respondText("{\"app\":\"couchdog-archive\",\"versionCode\":${Config.CODE ?: 0}}", ContentType.Application.Json) }
        get("/icon.png") {
            call.response.header(HttpHeaders.CacheControl, "public, max-age=86400")
            call.respondBytes(ICON, ContentType.Image.PNG)
        }
        // Titles' pictures, for anyone: Couchdog's apps load them without a pairing. Uncounted, as each is a small file from
        // memory, asks nothing of the Archive, and is kept by whoever loaded it.
        get("/pictures") { call.respondText(picturesPage(c.described.titles), ContentType.Text.Html) }
        for (method in listOf(HttpMethod.Get, HttpMethod.Head)) route("/pictures/{name}", method) {
            handle {
                val picture = c.described.picture(call.parameters["name"].orEmpty()) ?: return@handle call.reply(Reply.error(404, "not_found", "No such picture"))
                // Kept for good only under its own address, which changes with it: under another (one a newer or older version
                // of the connector gives), this isn't the picture meant, and the next time it may be.
                val its = call.request.queryParameters["v"] == picture.version
                call.response.header(HttpHeaders.CacheControl, if (its) "public, max-age=31536000, immutable" else "no-store")
                // The web app loads them from another site's page.
                call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                if (method == HttpMethod.Get) call.respondBytes(picture.bytes, ContentType.Image.JPEG)
                else call.respond(object : OutgoingContent.NoContent() {
                    override val contentLength = picture.bytes.size.toLong()
                    override val contentType = ContentType.Image.JPEG
                })
            }
        }
        c.selfUpdate?.let { updates -> route("/couchdog/v1/update") { updateRoutes(c, updates) } }
        post("/couchdog/pair") {
            val from = if (hosted) call.visitor(c).first else call.request.local.remoteAddress
            call.reply(call.receiveLimited()?.let { c.pairings.pair(it, from) } ?: tooBig())
        }
        // Hosted, a code for the Couchdog that asks (§5, revision 8), as a visit to the page gets one.
        post("/couchdog/pair/code") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            if (!hosted) return@post call.reply(Reply.error(404, "not_found", "This connector's code is on its page"))
            // A browser marks what a page sends (Origin, Sec-Fetch-*) and a Couchdog never does: refused, so a proxy in
            // front that answers CORS can't hand a page anyone's code.
            if (call.fromABrowser()) return@post call.reply(Reply.error(400, "bad_request", "Codes are given to a Couchdog, not to a page"))
            call.reply(call.receiveLimited()?.let { c.pairings.codeOnRequest(call.request.header(HttpHeaders.ContentType), it, call.visitor(c).first) } ?: tooBig())
        }
        delete("/couchdog/pair") {
            if (c.pairings.unpair(call.bearer())) call.respond(HttpStatusCode.NoContent) else call.reply(Reply.error(401, "unauthorized"))
        }
        route("/couchdog/v1/sources/{sourceId}") {
            get("titles") { call.paired(c) { p -> if (shows(p)) showTitles(c) else titles(c) } }
            get("titles/{id}") {
                call.paired(c) { p ->
                    if (shows(p)) show(c)?.let { reply(Reply.ok(c.showCatalogue.title(it))) } else film(c)?.let { reply(Reply.ok(c.catalogue.title(it))) }
                }
            }
            get("titles/{id}/play") {
                call.paired(c) { p ->
                    // A show is played by its episodes.
                    if (shows(p)) show(c)?.let { reply(Reply.error(404, "not_found", "${it.name} is played an episode at a time")) } else film(c)?.let { reply(c.play(it, p, visitor(c).first)) }
                }
            }
            get("titles/{id}/episodes") {
                call.paired(c) { p ->
                    if (shows(p)) show(c)?.let { reply(if (c.showCatalogue.catchingUp) notYet() else Reply.ok(Episodes(c.showCatalogue.episodes(it)))) }
                    else film(c)?.let { reply(Reply.error(404, "not_found", "A film has no episodes")) }
                }
            }
            get("episodes/{id}/show") { call.paired(c) { p -> episode(c, p)?.let { (show, _) -> reply(Reply.ok(ShowOf(show.id))) } } }
            get("episodes/{id}/play") { call.paired(c) { p -> episode(c, p)?.let { (show, e) -> reply(c.play(show, e, p, visitor(c).first)) } } }
            get("health") { call.paired(c) { p -> reply(Reply.ok(c.health(p, key(p)))) } }
            get("upcoming") {
                call.paired(c) { _ ->
                    if (parseTime(parameters["from"]) == null || parseTime(parameters["to"]) == null) {
                        return@paired reply(Reply.error(400, "bad_request", "from and to must be times"))
                    }
                    reply(Reply.ok(UpcomingList()))
                }
            }
            get("events") { call.paired(c) { p -> reply(c.pairings.events(p, key(p), parameters["stream"], parameters["after"])) } }
            post("events/test") {
                call.action(c) { stream ->
                    if (!c.pairings.mayTest(stream)) return@action Reply.error(429, "too_many", "At most 30 test events an hour", mapOf("Retry-After" to "3600"))
                    c.pairings.write(stream, "test")
                    Reply.said("Test event sent")
                }
            }
            // A stream source brings nothing into the library (§6.1), and has no piece but reads_ahead (§6.2).
            get("{...}") { call.paired(c) { _ -> reply(unsupported()) } }
            // The downloads piece's reads sent as POST for their bodies need no key (§6.4); without the piece, unsupported.
            for (read in listOf("downloads/status", "downloads/progress", "downloads/describe")) {
                post(read) { call.paired(c) { _ -> reply(unsupported()) } }
            }
            post("{...}") { call.unsupportedAction(c) }
            delete("{...}") { call.unsupportedAction(c) }
        }
        // Anything else isn't here; a body of JSON all the same (§1).
        route("{...}") { handle { call.reply(Reply.error(404, "not_found", "Nothing here")) } }
    }
}

/**
 * The connector's own update (§9), connector-wide, for any pairing's token: `GET` where it stands; `POST` asks it to
 * update: `202` when an update it got and checked is ready and still the newest, and it's about to stop and switch to
 * it; `409` otherwise, with `download` while it's getting one (this call started it if nothing had), without when
 * there's nothing to do. Never waits for a download.
 */
private fun io.ktor.server.routing.Route.updateRoutes(c: Connector, updates: SelfUpdate) {
    get {
        if (c.pairings.byToken(call.bearer()) == null) return@get call.reply(Reply.error(401, "unauthorized"))
        call.reply(Reply.ok(updates.state()))
    }
    post {
        if (c.pairings.byToken(call.bearer()) == null) return@post call.reply(Reply.error(401, "unauthorized"))
        val (switching, state) = updates.update()
        call.reply(Reply(if (switching) 202 else 409, json.encodeToString(SelfUpdate.State.serializer(), state)))
    }
}

/** The cookie that keeps a visit's code on the hosted page. */
private const val VISIT = "couchdog-archive-visit"

/** The hosted page: the visitor's own code, kept for their visit by a cookie, or why there's none. */
private suspend fun ApplicationCall.visitorPage(c: Connector) {
    val (from, scheme) = visitor(c)
    when (val v = c.pairings.visitorCode(request.cookies[VISIT], from)) {
        is Pairings.Visit.Code -> {
            val secure = if (scheme == "https") "; Secure" else ""
            response.header(HttpHeaders.SetCookie, "$VISIT=${v.id}; Path=/; Max-Age=${Pairings.CODE_LIFE.seconds}; HttpOnly; SameSite=Lax$secure")
            respondText(pairingPage(c.pageState(v.code, v.until)), ContentType.Text.Html)
        }
        Pairings.Visit.TooMany -> {
            response.header(HttpHeaders.RetryAfter, "3600")
            respondText(busyPage(tooMany = true), ContentType.Text.Html, HttpStatusCode.TooManyRequests)
        }
        Pairings.Visit.Full -> {
            response.header(HttpHeaders.RetryAfter, "300")
            respondText(busyPage(tooMany = false), ContentType.Text.Html, HttpStatusCode.ServiceUnavailable)
        }
    }
}

/**
 * The hosted page asking how it's doing ([PAGE_UPDATE], from its script): the code its visit has already, or that it has
 * none any more; never a new one. Another site's page can't ask: its browser says so, or asks first whether it may send
 * the header, which nothing here answers, and wouldn't send the cookie.
 */
private suspend fun ApplicationCall.visitorUpdate(c: Connector) {
    val visit = request.cookies[VISIT]
    val site = request.header("Sec-Fetch-Site")
    if (visit == null || (site != null && site != "same-origin")) return respondText(notAVisitPage(), ContentType.Text.Html)
    val v = c.pairings.codeOf(visit)
    respondText(if (v == null) goneUpdate() else pairingPage(c.pageState(v.code, v.until)), ContentType.Text.Html)
}

/**
 * Whether the hosted page's request is a visit: a top-level navigation (`Sec-Fetch-Dest: document` with `Sec-Fetch-Mode:
 * navigate`), or a request without them (an older browser, curl). An image, frame or script another site loads isn't.
 */
private fun ApplicationCall.isVisit(): Boolean {
    val dest = request.header("Sec-Fetch-Dest")
    val mode = request.header("Sec-Fetch-Mode")
    return (dest == null && mode == null) || (dest == "document" && mode == "navigate")
}

/** Whether a request carries what a browser adds to what a page sends: `Origin` or `Sec-Fetch-Site`/`Sec-Fetch-Mode`. */
private fun ApplicationCall.fromABrowser(): Boolean =
    listOf(HttpHeaders.Origin, "Sec-Fetch-Site", "Sec-Fetch-Mode").any { request.header(it) != null }

/** Hosted, where the visitor is and over which scheme they came, behind the proxy when `BEHIND_FORWARDING` is on. */
private fun ApplicationCall.visitor(c: Connector): Pair<String, String> = forwardedFrom(
    request.local.remoteAddress, request.local.scheme, request.header("X-Forwarded-For"), request.header("X-Forwarded-Proto"),
    trusted = c.config.behindForwarding == true,
)

/** The most a request's body may hold: every body this protocol sends is far smaller. */
private const val MAX_BODY = 64 * 1024

private fun tooBig() = Reply.error(400, "bad_request", "The body is over 64 KB")

/** The request's body as text, or `null` when it's over [MAX_BODY]: never read further than that. */
private suspend fun ApplicationCall.receiveLimited(): String? {
    request.header(io.ktor.http.HttpHeaders.ContentLength)?.toLongOrNull()?.let { if (it > MAX_BODY) return null }
    val bytes = receiveChannel().readBuffer(MAX_BODY + 1L).readByteArray()
    return if (bytes.size > MAX_BODY) null else bytes.toString(Charsets.UTF_8)
}

private fun unsupported() = Reply.error(501, "unsupported", "The Internet Archive's movies are streams: nothing to get, keep or delete")

private suspend fun ApplicationCall.reply(r: Reply) {
    r.headers.forEach { (k, v) -> response.header(k, v) }
    if (r.body == null) respond(HttpStatusCode.fromValue(r.status)) else respondText(r.body, ContentType.Application.Json, HttpStatusCode.fromValue(r.status))
}

private fun ApplicationCall.bearer(): String? = request.header("Authorization")?.takeIf { it.startsWith("Bearer ") }?.removePrefix("Bearer ")?.trim()

/** The call's pairing, if its token was paired for the `SourceId` it names (§5); else it's refused. */
private suspend fun RoutingCall.paired(c: Connector, body: suspend RoutingCall.(Pairing) -> Unit) {
    val pairing = c.pairings.byToken(bearer()) ?: return reply(Reply.error(401, "unauthorized"))
    if (pairing.sources[parameters["sourceId"]] == null) return reply(Reply.error(403, "forbidden", "This token isn't for ${parameters["sourceId"]}"))
    body(pairing)
}

/** The `Idempotency-Key`'s refusal (§6.4): `bad_request` when it's missing or over 64 characters; `null` when it's fine. */
private fun RoutingCall.keyRefusal(): Reply? {
    val key = request.header("Idempotency-Key")
    return when {
        key.isNullOrEmpty() -> Reply.error(400, "bad_request", "No Idempotency-Key")
        key.length > 64 -> Reply.error(400, "bad_request", "The Idempotency-Key is over 64 characters")
        else -> null
    }
}

/** An action a stream source doesn't have (§6.4's order): the token, then the key's presence, then `unsupported`; the key isn't looked up. */
private suspend fun RoutingCall.unsupportedAction(c: Connector) = paired(c) { _ -> reply(keyRefusal() ?: unsupported()) }

/** An action (§6.4): the token, then an `Idempotency-Key`, then the same key's earlier answer, then the action itself. */
private suspend fun RoutingCall.action(c: Connector, act: suspend (StreamState) -> Reply) = paired(c) { p ->
    keyRefusal()?.let { return@paired reply(it) }
    val key = request.header("Idempotency-Key")!!
    val stream = p.streams.getValue(p.sources.getValue(parameters["sourceId"]!!))
    val text = receiveLimited() ?: return@paired reply(tooBig())
    val body = bodyValue(text) ?: return@paired reply(Reply.error(400, "bad_request", "The body isn't JSON"))
    val what = "${request.httpMethod.value} ${request.path()}"
    when (val claim = c.pairings.claim(stream, key, what, body)) {
        is Pairings.Claim.Answer -> reply(claim.reply)
        Pairings.Claim.Go -> {
            val r = runCatching { act(stream) }.getOrElse { Reply.error(503, "not_ready", "Something went wrong in the connector") }
            c.pairings.answered(stream, key, r)
            reply(r)
        }
    }
}

private suspend fun RoutingCall.titles(c: Connector) {
    val ids = parameters["ids"]
    if (ids != null) {
        val asked = runCatching { json.parseToJsonElement(ids) as? JsonObject }.getOrNull()
            ?.mapValues { (it.value as? JsonPrimitive)?.contentOrNull }
            ?.takeIf { m -> m.values.none { it == null } }
            ?: return reply(Reply.error(400, "bad_request", "ids isn't a JSON object of strings"))
        @Suppress("UNCHECKED_CAST")
        val found = c.catalogue.byIds(asked as Map<String, String>)
        return reply(if (found.isEmpty() && c.catalogue.catchingUp) notYet() else Reply.ok(Titles(found.map { c.catalogue.title(it) })))
    }
    if (c.catalogue.catchingUp) return reply(notYet())
    val after = parameters["after"]?.let { it.toIntOrNull() ?: return reply(Reply.error(400, "bad_request", "after isn't an id")) } ?: 0
    val limit = parameters["limit"]?.let { it.toIntOrNull() ?: return reply(Reply.error(400, "bad_request", "limit isn't a number")) } ?: 500
    val (page, next) = c.catalogue.page(after, limit.coerceIn(1, 1000))
    reply(Reply.ok(TitlePage(page.map { c.catalogue.title(it) }, next)))
}

/**
 * While it reads again titles it lost: it can't say what it has, so Couchdog keeps what it knows. Said of its lists, and
 * of a title it hasn't found again; one it has is answered.
 */
private fun notYet() = Reply.error(503, "not_ready", "It's finding its movies and shows again", mapOf("Retry-After" to "60"))

/** The source key a call is for, in its pairing. */
private fun RoutingCall.key(p: Pairing): String = p.sources.getValue(parameters["sourceId"]!!)

private fun RoutingCall.shows(p: Pairing) = key(p) == Connector.SHOWS

private suspend fun RoutingCall.showTitles(c: Connector) {
    val ids = parameters["ids"]
    if (ids != null) {
        val asked = runCatching { json.parseToJsonElement(ids) as? JsonObject }.getOrNull()
            ?.mapValues { (it.value as? JsonPrimitive)?.contentOrNull }
            ?.takeIf { m -> m.values.none { it == null } }
            ?: return reply(Reply.error(400, "bad_request", "ids isn't a JSON object of strings"))
        @Suppress("UNCHECKED_CAST")
        val found = c.showCatalogue.byIds(asked as Map<String, String>)
        return reply(if (found.isEmpty() && c.showCatalogue.catchingUp) notYet() else Reply.ok(Titles(found.map { c.showCatalogue.title(it) })))
    }
    if (c.showCatalogue.catchingUp) return reply(notYet())
    val after = parameters["after"]?.let { it.toIntOrNull() ?: return reply(Reply.error(400, "bad_request", "after isn't an id")) } ?: 0
    val limit = parameters["limit"]?.let { it.toIntOrNull() ?: return reply(Reply.error(400, "bad_request", "limit isn't a number")) } ?: 500
    val (page, next) = c.showCatalogue.page(after, limit.coerceIn(1, 1000))
    reply(Reply.ok(TitlePage(page.map { c.showCatalogue.title(it) }, next)))
}

private suspend fun RoutingCall.show(c: Connector): Show? {
    val show = parameters["id"]?.toIntOrNull()?.let { c.showCatalogue.byId(it) }
    if (show == null) reply(if (c.showCatalogue.catchingUp) notYet() else Reply.error(404, "not_found", "No such show here"))
    return show
}

/** The episode a call names, with its show: only the shows source has episodes. */
private suspend fun RoutingCall.episode(c: Connector, p: Pairing): Pair<Show, ShowEpisode>? {
    val found = if (shows(p)) parameters["id"]?.toIntOrNull()?.let { c.showCatalogue.episode(it) } else null
    if (found == null) reply(if (shows(p) && c.showCatalogue.catchingUp) notYet() else Reply.error(404, "not_found", "No such episode here"))
    return found
}

private suspend fun RoutingCall.film(c: Connector): Film? {
    val film = parameters["id"]?.toIntOrNull()?.let { c.catalogue.byId(it) }
    if (film == null) reply(if (c.catalogue.catchingUp) notYet() else Reply.error(404, "not_found", "No such film here"))
    return film
}
