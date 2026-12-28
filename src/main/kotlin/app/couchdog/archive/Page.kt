package app.couchdog.archive

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** What the connector's pairing page shows (spec §5, revision 5). */
class PageState(
    val code: String,
    val until: Instant,
    /** How many Couchdogs it's paired with; `null` hosted, where that's nobody's business but the connector's. */
    val paired: Int?,
    val films: Int,
    val filmsRead: ReadState,
    val shows: Int,
    val episodes: Int,
    val showsRead: ReadState,
    /** When it's shown, and whether each read is running, so a failed read says when it's tried again. */
    val now: Instant = Instant.now(),
    val filmsRunning: Boolean = false,
    val showsRunning: Boolean = false,
)

/** What the connector is, on its page. */
const val WHAT = "Public-domain and Creative Commons films and shows from the Internet Archive, for Couchdog"

/**
 * The pairing page, for the household: the code that's good now, large and as text (not drawn by a script), that it
 * changes every 10 minutes, and how the catalogue is doing. A small script fetches the page every few seconds and
 * shows it afresh once the code has changed; without scripts, the page reloads itself every 30 seconds.
 */
fun pairingPage(s: PageState): String {
    val read = { r: ReadState, running: Boolean ->
        when (r) {
            ReadState.Never -> "being read for the first time"
            is ReadState.Read -> "read ${time(r.at)}"
            is ReadState.Failed -> "couldn't be read ${time(r.at)}. ${esc(r.why)} ${Words.tryingAgain(java.time.Duration.between(s.now, r.retryAt), running)}"
        }
    }
    val couchdogs = when (s.paired) {
        null -> null
        0 -> "No Couchdog yet"
        1 -> "1 Couchdog"
        else -> "${s.paired} Couchdogs"
    }
    val hosted = s.paired == null
    val about = if (hosted) {
        "<p>Enter it in Couchdog to pair. It's yours alone, good for 10 minutes, and used once: anyone else who opens this page gets their own.</p>"
    } else {
        "<p>Enter it in Couchdog to pair. It changes every 10 minutes, and this page shows the new one by itself.</p>"
    }
    return page(
        title = "${Connector.NAME}: pairing code",
        body = """
            |<section class="card" aria-labelledby="code-label">
            |<h2 id="code-label">Pairing code</h2>
            |<p class="code" id="code" data-code="${esc(s.code)}"><span>${esc(s.code.take(3))}</span><span>${esc(s.code.drop(3))}</span></p>
            |$about
            |<p class="muted">This one is good until <time datetime="${s.until.wire()}" data-show="time">${UNTIL.format(s.until)}</time>.</p>
            |</section>
            |<dl class="status">
            |${couchdogs?.let { "<div><dt>Paired with</dt><dd>$it</dd></div>" } ?: ""}
            |<div><dt>Films</dt><dd>${count(s.films)}, ${read(s.filmsRead, s.filmsRunning)}</dd></div>
            |<div><dt>Shows</dt><dd>${count(s.shows)} (${count(s.episodes)} episodes), ${read(s.showsRead, s.showsRunning)}</dd></div>
            |</dl>
            |<p class="muted small">Only titles whose rights metadata names a Creative Commons licence or the public domain, and that name the title in IMDb, are offered.</p>
            |${if (hosted) "<p class=\"muted small\">$PRIVACY</p>" else ""}
            |<noscript><p class="muted small">This page reloads itself every 30 seconds.</p></noscript>
            |<script>$SCRIPT</script>
            |""".trimMargin(),
        refresh = true,
    )
}

/** The page for a request from outside the household (`403`): the code is shown only on the household's network, and in the log. */
fun refusedPage(): String = page(
    title = Connector.NAME,
    body = """
        |<section class="card">
        |<h2>Pairing code</h2>
        |<p>This page shows the pairing code only on the household's own network: from this machine, a private network or a tailnet.</p>
        |<p class="muted">Whoever runs the connector can also read the code in its log.</p>
        |</section>
        |""".trimMargin(),
    refresh = false,
)

/**
 * The hosted page for a load that isn't a visit (an image, a frame or a script on another site): no code is made for
 * it, so no other site can spend a visitor's codes by loading the page.
 */
fun notAVisitPage(): String = page(
    title = Connector.NAME,
    body = """
        |<section class="card">
        |<h2>Pairing code</h2>
        |<p>Open this page in your browser to be given a pairing code.</p>
        |</section>
        |""".trimMargin(),
    refresh = false,
)

/** Every picture it gives of [titles], with its credit, licence, source, and what was changed: what Creative Commons asks for. */
fun picturesPage(titles: List<DescribedTitle>): String = page(
    title = "${Connector.NAME}: pictures",
    body = titles.joinToString("\n", "<p>The pictures it gives of its titles, each one's maker and licence, and what was changed.</p>\n") { t ->
        "<section class=\"card picture\"><h2>${esc(t.name)}</h2>" +
            listOfNotNull(t.poster?.let { "Poster" to it }, t.wide?.let { "Wide picture" to it }).joinToString("") { (what, p) ->
                "<p><a href=\"/pictures/${t.imdb}${if (p === t.wide) "-wide" else ""}.jpg\">$what</a>: ${esc(p.credit)}<br>" +
                    "<a href=\"${esc(p.licence)}\">${esc(licenceName(p.licence))}</a> · <a href=\"${esc(p.source)}\">Where it's from</a><br>" +
                    "<span class=\"muted small\">${esc(p.changed)} ${esc(p.checked)}</span></p>"
            } + "</section>"
    },
    refresh = false,
)

/** What a licence's address is called: "CC BY-ND 2.0", "Public domain". */
private fun licenceName(address: String): String =
    Regex("creativecommons\\.org/licenses/([a-z-]+)/([0-9.]+)").find(address)?.let { "CC ${it.groupValues[1].uppercase()} ${it.groupValues[2]}" } ?: "Public domain"

/** What the hosted connector keeps of anyone's watching, on its page. */
const val PRIVACY = "It keeps no record of what anyone plays. Playing a title asks it for the file's address at the Internet Archive, and the film comes " +
    "from the Archive itself. Couchdog's apps load its titles' pictures from it, and it keeps no record of that either. Each Couchdog paired with it has its own pairing, which no other can read."

/** The hosted page when no code can be given just now: [tooMany] codes from this address this hour, else it's full. */
fun busyPage(tooMany: Boolean): String = page(
    title = Connector.NAME,
    body = """
        |<section class="card">
        |<h2>Pairing code</h2>
        |<p>${if (tooMany) "This address has been given as many codes as it can have this hour. Try again in an hour." else "It's giving out as many codes as it can just now. Try again in a few minutes."}</p>
        |<p class="muted">The page keeps your code for you with a cookie, so it doesn't need a new one each time it reloads.</p>
        |</section>
        |""".trimMargin(),
    refresh = false,
)

private fun page(title: String, body: String, refresh: Boolean) = """
    |<!doctype html>
    |<html lang="en">
    |<head>
    |<meta charset="utf-8">
    |<meta name="viewport" content="width=device-width, initial-scale=1">
    |<meta name="color-scheme" content="light dark">
    |<title>${esc(title)}</title>
    |${if (refresh) "<noscript><meta http-equiv=\"refresh\" content=\"30\"></noscript>" else ""}
    |<style>$STYLE</style>
    |</head>
    |<body>
    |<main>
    |<header><h1>${esc(Connector.NAME)}</h1><p class="what">${esc(WHAT)}.</p></header>
    |$body
    |</main>
    |</body>
    |</html>
    |""".trimMargin()

private val UNTIL = DateTimeFormatter.ofPattern("HH:mm 'UTC'").withZone(ZoneOffset.UTC)
private val READ_AT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC)

private fun time(at: Instant) = """<time datetime="${at.wire()}">${READ_AT.format(at)}</time>"""

private fun count(n: Int) = String.format(java.util.Locale.US, "%,d", n)

/** [text] safe in HTML's text and attributes. */
fun esc(text: String): String = buildString {
    for (ch in text) when (ch) {
        '&' -> append("&amp;")
        '<' -> append("&lt;")
        '>' -> append("&gt;")
        '"' -> append("&quot;")
        '\'' -> append("&#39;")
        else -> append(ch)
    }
}

private val STYLE = """
:root{--bg:#f5f3ee;--card:#fff;--text:#1d1c1a;--muted:#5d5950;--line:#e2ddd2;--accent:#1d1c1a}
@media (prefers-color-scheme:dark){:root{--bg:#141413;--card:#1f1e1c;--text:#eeece7;--muted:#aaa69c;--line:#34322e;--accent:#fff}}
*{box-sizing:border-box}
body{margin:0;background:var(--bg);color:var(--text);font:16px/1.5 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif}
main{max-width:34rem;margin:0 auto;padding:2rem 1rem 3rem}
h1{font-size:1.5rem;margin:0}
.what{color:var(--muted);margin:.25rem 0 1.5rem}
.card{background:var(--card);border:1px solid var(--line);border-radius:16px;padding:1.25rem 1.25rem 1rem}
h2{font-size:.85rem;font-weight:600;letter-spacing:.06em;text-transform:uppercase;color:var(--muted);margin:0}
.code{display:flex;gap:.35em;justify-content:center;margin:.75rem 0 1rem;font:700 clamp(3rem,17vw,5.5rem)/1.1 ui-monospace,"SF Mono",Menlo,Consolas,monospace;font-variant-numeric:tabular-nums;color:var(--accent);letter-spacing:.04em}
.card p{margin:.5rem 0}
.picture{margin-bottom:1rem;overflow-wrap:anywhere}
a{color:inherit}
.muted{color:var(--muted)}
.small{font-size:.875rem}
.status{margin:1.5rem 0 1rem;display:grid;gap:.5rem}
.status div{display:grid;grid-template-columns:7.5rem 1fr;gap:.75rem}
.status dt{color:var(--muted)}
.status dd{margin:0;overflow-wrap:anywhere}
@media (max-width:22rem){.status div{grid-template-columns:1fr;gap:0}}
""".trim()

/** Local times for its `<time>`s, and the page afresh once the code it shows has changed. */
private val SCRIPT = """
(function(){
document.querySelectorAll('time').forEach(function(el){var d=new Date(el.getAttribute('datetime'));if(isNaN(d))return;
el.textContent=el.getAttribute('data-show')==='time'?d.toLocaleTimeString([],{hour:'numeric',minute:'2-digit'}):d.toLocaleString([],{dateStyle:'medium',timeStyle:'short'});});
var shown=document.getElementById('code').getAttribute('data-code');
setInterval(function(){fetch(location.pathname,{cache:'no-store'}).then(function(r){return r.ok?r.text():null}).then(function(t){
var m=t&&t.match(/data-code="(\d{6})"/);if(m&&m[1]!==shown)location.reload();}).catch(function(){});},5000);
})();
""".trim()
