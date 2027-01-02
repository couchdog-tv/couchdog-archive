package app.couchdog.archive

import java.time.Duration
import java.time.Instant

/** How one of its lists is doing: how many titles, how its last read went, and how far one that's running has got. */
class Finding(val titles: Int, val state: ReadState, val readWhole: Boolean, val progress: Pair<Int, Int>? = null)

/** What the connector's pairing page shows (spec §5, revision 5). */
class PageState(
    val code: String,
    val until: Instant,
    /** How many Couchdogs it's paired with; `null` hosted, where that's nobody's business but the connector's. */
    val paired: Int?,
    val movies: Finding,
    val shows: Finding,
    val episodes: Int,
    /** When it's shown, so a failed read says when it's tried again, and a code about to change says so. */
    val now: Instant = Instant.now(),
)

/** What the connector is, on its page. */
const val WHAT = "Public domain and Creative Commons movies and shows from the Internet Archive, for Couchdog"

/** Where its code goes, on its page; `data-gone` takes the end's place once the code no longer works. */
const val WHERE = "In Couchdog, go to You › This Couchdog › Sources. Choose Add a source, then Internet Archive, " +
    "<span id=\"enter\" data-gone=\"then choose New code here and enter it.\">and enter this code.</span>"

/** The same on a hosted copy's page: found by its address (its script puts it in), and Couchdog may need no code. */
const val WHERE_HOSTED = "In Couchdog, go to You › This Couchdog › Sources. Choose Add a source, type <b id=\"address\">this page's address</b>, " +
    "then choose Check. If Couchdog asks for a code, " +
    "<span id=\"enter\" data-gone=\"choose New code and enter it.\">enter this one.</span>"

/** What the page's script sends with its requests for itself. */
const val PAGE_UPDATE = "X-Page-Update"

/** How long before a code changes the page says so. */
private val SAYS_NEW_CODE: Duration = Duration.ofMinutes(2)

/**
 * The pairing page, for the household: the code that's good now, large and as text (not drawn by a script), where it
 * goes, and how many movies and shows there are, or how far finding them has got. A small script fetches the page every
 * few seconds and shows what changed; without scripts, the page reloads itself every 30 seconds.
 */
fun pairingPage(s: PageState): String {
    val couchdogs = when (s.paired) {
        null -> null
        0 -> "No Couchdog yet"
        1 -> "1 Couchdog"
        else -> "${s.paired} Couchdogs"
    }
    val left = Duration.between(s.now, s.until)
    val shows = "${count(s.shows.titles)} (${if (s.episodes == 1) "1 episode" else "${count(s.episodes)} episodes"})"
    return page(
        title = "${Connector.NAME}: pairing code",
        body = """
            |<section class="card" aria-labelledby="code-label">
            |<h2 id="code-label">Pairing code</h2>
            |<p class="code" id="code" data-left="${left.seconds.coerceAtLeast(0)}" data-code="${esc(s.code)}">${esc(s.code.take(3))}-${esc(s.code.drop(3))}</p>
            |<p class="copy"><button type="button" id="copy" hidden>$COPY</button></p>
            |<p class="muted small new" id="new">${if (left <= SAYS_NEW_CODE) Words.newCodeIn(left) else ""}</p>
            |<p class="where">${if (s.paired == null) WHERE_HOSTED else WHERE}</p>
            |</section>
            |<dl class="status" id="status">
            |${couchdogs?.let { "<div><dt>Paired with</dt><dd>$it</dd></div>" } ?: ""}
            |<div><dt>Movies</dt><dd>${found(s.movies, Words.MOVIES, count(s.movies.titles), s.now)}</dd></div>
            |<div><dt>Shows</dt><dd>${found(s.shows, Words.SHOWS, shows, s.now)}</dd></div>
            |</dl>
            |${if (s.paired == null) "<p class=\"muted small\">$PRIVACY</p>" else ""}
            |<script>$SCRIPT</script>
            |""".trimMargin(),
        refresh = true,
    )
}

/** How many of [what] there are ([many]), with how far a first read has got, or why the last one failed; never a bare 0 while it looks. */
private fun found(f: Finding, what: String, many: String, now: Instant): String {
    val doing = when (val r = f.state) {
        is ReadState.Failed -> "${esc(r.why)} ${Words.tryingAgain(Duration.between(now, r.retryAt), f.progress != null)}"
        else -> if (f.readWhole) null else Words.finding(what, f.progress)
    }
    return when {
        doing == null -> many
        f.titles == 0 -> doing
        else -> "$many<br><span class=\"muted small\">$doing</span>"
    }
}

/** The page for a request from outside the household (`403`): the code is shown only on the household's network, and in the log. */
fun refusedPage(): String = page(
    title = Connector.NAME,
    body = """
        |<section class="card">
        |<h2>Pairing code</h2>
        |<p>The pairing code shows only on your home network. Open this page on a device there.</p>
        |<p class="muted">The code is also in the connector's log.</p>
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
        |<p>Open this page in your browser to get a pairing code.</p>
        |</section>
        |""".trimMargin(),
    refresh = false,
)

/** The answer to the hosted page's script once its visit's code has been used or is too old. */
fun goneUpdate(): String = "<!doctype html><p id=\"gone\"></p>"

/** Every picture it gives of [titles], with its credit, licence, source, and what was changed: what Creative Commons asks for. */
fun picturesPage(titles: List<DescribedTitle>): String = page(
    title = "${Connector.NAME}: pictures",
    body = titles.joinToString("\n", "<p>Who made each picture, its license, and what was changed.</p>\n") { t ->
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
const val PRIVACY = "This site is asked where a movie or episode is each time you play one. It keeps no record of that, or of the pictures " +
    "your apps load. What you play comes from the Internet Archive."

/** The hosted page when no code can be given just now: [tooMany] codes from this address this hour, else it's full. */
fun busyPage(tooMany: Boolean): String = page(
    title = Connector.NAME,
    body = """
        |<section class="card">
        |<h2>Pairing code</h2>
        |<p>${if (tooMany) "Can't give you another code. Your network has reached this hour's limit. Try again in an hour." else "Can't give you a code. Too many people are asking for one. Try again."}</p>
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
    |<link rel="icon" type="image/png" href="/icon.png">
    |${if (refresh) "<noscript><meta http-equiv=\"refresh\" content=\"30\"></noscript>" else ""}
    |<style>$STYLE</style>
    |</head>
    |<body>
    |<main>
    |<header><img src="/icon.png" alt="" width="64" height="64"><div><h1>${esc(Connector.NAME)}</h1><p class="what">${esc(WHAT)}.</p></div></header>
    |$body
    |</main>
    |</body>
    |</html>
    |""".trimMargin()

private fun count(n: Int) = Words.count(n)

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
header{display:flex;align-items:center;gap:1rem;margin-bottom:1.5rem}
header img{flex:none}
.what{color:var(--muted);margin:.25rem 0 0}
.card{background:var(--card);border:1px solid var(--line);border-radius:16px;padding:1.25rem 1.25rem 1rem}
h2{font-size:.85rem;font-weight:600;letter-spacing:.06em;text-transform:uppercase;color:var(--muted);margin:0}
.card:not(.picture){text-align:center}
.code{margin:.75rem 0 .5rem;font:700 clamp(2.5rem,15vw,5rem)/1.1 ui-monospace,"SF Mono",Menlo,Consolas,monospace;font-variant-numeric:tabular-nums;color:var(--accent);white-space:nowrap;-webkit-user-select:all;user-select:all;cursor:pointer}
button{font-family:inherit;font-size:1rem;font-weight:600;line-height:1;color:var(--bg);background:var(--accent);border:0;border-radius:999px;padding:.75rem 1.5rem;min-width:7.5rem;cursor:pointer}
button:focus-visible{outline:3px solid var(--muted);outline-offset:3px}
.new:empty{display:none}
.card .where{margin:1.25rem 0 .5rem}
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

/** Its icon (`src/main/resources/icon.png`), on its pages. */
val ICON: ByteArray by lazy { Connector::class.java.getResourceAsStream("/icon.png")!!.use { it.readBytes() } }

/** The button under the code, and what it says once the code is copied, or only chosen, where the browser won't copy it. */
private const val COPY = "Copy"
private const val COPIED = "Copied"
private const val CHOSEN = "Selected"

/** The same button once the code no longer works: it opens the page again, for a new one. */
private const val NEW_CODE = "New code"

/**
 * Copies the code whole, with its dash, and shows what changed on the page without loading it again, so a code that's
 * selected stays so. `navigator.clipboard` is there at `localhost` and over HTTPS only: elsewhere it chooses the code and
 * asks the browser the older way, and where that's refused too, the code is left chosen, ready to copy. A code whose time
 * is up is taken away by the page itself, so it goes even when the connector can't be reached. A browser slows a hidden
 * page's timers, so it looks again as it's shown.
 */
private val SCRIPT = """
(function(){
var code=document.getElementById('code'),copy=document.getElementById('copy'),address=document.getElementById('address'),enter=document.getElementById('enter'),steps=enter.textContent,back,gone=false,ends;
function good(from){ends=Date.now()+1000*from.getAttribute('data-left');if(gone){gone=false;code.hidden=false;copy.textContent='$COPY';enter.textContent=steps;}}
function over(){if(gone)return;gone=true;clearTimeout(back);code.hidden=true;code.textContent='';document.getElementById('new').textContent='';copy.textContent='$NEW_CODE';enter.textContent=enter.getAttribute('data-gone');}
function choose(){var r=document.createRange();r.selectNodeContents(code);var s=getSelection();s.removeAllRanges();s.addRange(r);}
function say(t){copy.textContent=t;clearTimeout(back);back=setTimeout(function(){copy.textContent='$COPY';},2000);}
function older(){choose();var ok=false;try{ok=document.execCommand('copy');}catch(e){}say(ok?'$COPIED':'$CHOSEN');}
if(address)address.textContent=location.origin;
good(code);
copy.hidden=false;
copy.addEventListener('click',function(){
if(gone){location.reload();return;}
check();if(gone)return;
if(navigator.clipboard&&window.isSecureContext)navigator.clipboard.writeText(code.textContent).then(function(){say('$COPIED');},older);else older();});
code.addEventListener('click',choose);
function update(){fetch(location.pathname,{cache:'no-store',headers:{'$PAGE_UPDATE':'1'}}).then(function(r){return r.ok?r.text():null}).then(function(t){
if(!t)return;var d=new DOMParser().parseFromString(t,'text/html');if(d.getElementById('gone'))over();var now=d.getElementById('code');if(!now)return;good(now);
['code','new','status'].forEach(function(id){var a=document.getElementById(id),b=d.getElementById(id);
if(a.innerHTML!==b.innerHTML){a.innerHTML=b.innerHTML;if(id==='code')a.setAttribute('data-code',b.getAttribute('data-code'));}});
}).catch(function(){});}
setInterval(update,5000);
function check(){if(!gone&&Date.now()>=ends){over();update();}}
setInterval(check,1000);
document.addEventListener('visibilitychange',function(){if(!document.hidden){check();update();}});
})();
""".trim()
