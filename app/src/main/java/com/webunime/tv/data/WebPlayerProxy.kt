package com.webunime.tv.data

import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.util.concurrent.TimeUnit

/**
 * Port ringan dari reverse-proxy web (plugins/embed-proxy.js) untuk WebView app.
 *
 * Bedanya dengan web: kita TIDAK menulis ulang URL ke path proxy. WebView tetap
 * membuka URL asli, lalu setiap request ke host player/CDN di-intercept di
 * [intercept] untuk menambah header spoofing (Referer/Origin/X-Embed) dan
 * membersihkan HTML + menyuntik shim JS. Domain iklan diblok di level jaringan.
 *
 * Ini menyamakan perilaku pemutaran Cast / TurboVIP / Hydrax dengan versi web.
 */
object WebPlayerProxy {

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

    private val client = OkHttpClient.Builder()
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 24
                maxRequestsPerHost = 12
            },
        )
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /** Segmen video/audio HLS-MP4: biarkan Chromium unduh langsung (1080p jadi mulus). */
    private val heavyMediaPath = Regex(
        """\.(ts|m4s|m4v|mp4|webm|mkv|aac|mp3|ogg|wav|flv)(\?|#|$)""",
        RegexOption.IGNORE_CASE,
    )

    /** Host player / CDN yang kita kelola (spoof header + sanitasi HTML). */
    private val managedHost = Regex(
        "(playeriframe|videonode|turbovid|emturbo|turboviplay|turbosplayer|gn1r5n|mfw09|hownetwork|" +
            "abyss|iamcdn|short\\.icu|abysscdn|morphify|tiktokcdn|sptvp|" +
            "playcdn|p2pplay|" +
            "googleusercontent|storage\\.googleapis\\.com|img-place)",
        RegexOption.IGNORE_CASE
    )

    /** Domain iklan / pop-under yang diblok total. */
    private val adHost = Regex(
        "(doubleclick|exoclick|exosrv|propeller|propellerads|adsterra|popads|popcash|" +
            "clickadu|onclckds|hilltopads|adnxs|adservice\\.google|taboola|outbrain|mgid|" +
            "revcontent|bidgear|adskeeper|juicyads|trafficjunky|clickaine|onclickperformance|" +
            "adsco\\.re|clickunder|decafeligiblyhad|uyeouyeo|histats|adtng|a-ads|" +
            "admaven|mgcash|monetag|hyperss|tsyndicate)",
        RegexOption.IGNORE_CASE
    )

    /** Cast (Byse) ganti-ganti domain: gn1r5n.org → mfw09.org. */
    fun isCastHost(host: String): Boolean = host.contains("gn1r5n") || host.contains("mfw09")

    fun isAdRequest(url: String): Boolean = adHost.containsMatchIn(url)
    fun isManaged(url: String): Boolean = managedHost.containsMatchIn(url)

    /**
     * Host Hydrax/abyss punya proteksi anti-direct-access (cek window.top===self)
     * dan anti-tamper. HTML-nya tidak boleh disanitasi; harus dimuat di dalam iframe.
     */
    fun isAbyss(url: String): Boolean {
        val h = hostOf(url)
        return h.contains("abyss") || h.contains("iamcdn") || h.contains("short.icu")
    }

    /** TurboVIP / emturbovid: harus di iframe agar gate iframePlay & domainEmbed lolos. */
    fun isTurbo(url: String): Boolean {
        val h = hostOf(url)
        if (h.contains("playeriframe") || h.contains("videonode")) return false
        return h.contains("turbo") || h.contains("emturbo")
    }

    /**
     * Wrapper HTML agar Hydrax berjalan di dalam iframe (bukan dokumen top).
     * Script bridge: iframe lintas-origin tidak bisa memanggil @JavascriptInterface
     * dari frame anak (targetSdk>=17), jadi kualitas dikirim via postMessage ke
     * parent → WebunimePlayback.
     */
    fun abyssWrapperHtml(embedUrl: String): String = """
        <!DOCTYPE html><html><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <style>
        html,body{margin:0;padding:0;height:100%;width:100%;background:#000;overflow:hidden}
        iframe#wuEmbed{
          border:0!important;outline:0!important;box-shadow:none!important;
          margin:0!important;padding:0!important;
          width:100vw!important;height:100vh!important;display:block;
          background:#000!important;
        }
        </style></head>
        <body>
        <iframe id="wuEmbed" src="$embedUrl" allow="autoplay; fullscreen; encrypted-media"
        allowfullscreen scrolling="no"></iframe>
        <script>
        (function(){
${wrapperIframeBridgeJs()}
        })();
        </script>
        </body></html>
    """.trimIndent()

    /** Base URL wrapper: seolah embed berasal dari playeriframe.sbs. */
    const val ABYSS_WRAPPER_BASE = "https://playeriframe.sbs/"

    const val VIDEONODE_WRAPPER_BASE = "https://videonode.de/"

    /**
     * Bootstrap /iframe3/: Chromium POST /api.php (OkHttp sering 403 CF),
     * lalu kirim embedUrl ke [WebunimePlayback.onResolvedEmbed] agar Turbo/Hydrax
     * memakai wrapper yang sudah terbukti jalan.
     */
    fun iframe3BootstrapHtml(server: String, id: String): String {
        val safeServer = server.filter { it.isLetterOrDigit() }.ifBlank { "turbovip" }
        val safeId = id
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\"", "\\\"")
            .replace("</", "<\\/")
        // Warm iframe: cookie/CF Chromium; lalu POST api.php → embedUrl ke bridge.
        return """
            <!DOCTYPE html><html><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <style>
            html,body{margin:0;height:100%;width:100%;background:#000;color:#ddd;
              font-family:sans-serif;display:flex;align-items:center;justify-content:center}
            iframe#wuWarm{position:absolute;width:1px;height:1px;opacity:0;pointer-events:none;border:0}
            </style></head>
            <body><div id="msg">Memuat server…</div>
            <iframe id="wuWarm" src="/iframe3/$safeServer/$safeId"></iframe>
            <script>
            (function(){
              var doneOnce = false;
              var body = 'host=' + encodeURIComponent('$safeServer') +
                '&id=' + encodeURIComponent('$safeId');
              function done(url){
                if (doneOnce) return;
                doneOnce = true;
                try { WebunimePlayback.onResolvedEmbed(url || ''); } catch (e) {}
              }
              function resolve(){
                fetch('/api.php', {
                  method: 'POST',
                  headers: {
                    'Content-Type': 'application/x-www-form-urlencoded',
                    'Accept': 'application/json, text/plain, */*'
                  },
                  body: body,
                  credentials: 'include'
                }).then(function(r){
                  if (!r.ok) throw new Error('http');
                  return r.json();
                }).then(function(j){
                  done(j && j.embedUrl ? String(j.embedUrl) : '');
                }).catch(function(){ done(''); });
              }
              var warm = document.getElementById('wuWarm');
              var kicked = false;
              function kick(){
                if (kicked) return;
                kicked = true;
                setTimeout(resolve, 400);
              }
              if (warm) {
                warm.addEventListener('load', kick);
                warm.addEventListener('error', kick);
              }
              setTimeout(kick, 2200);
            })();
            </script></body></html>
        """.trimIndent()
    }

    /**
     * Bridge parent↔iframe: play/pause/toggle + kick autoplay berulang
     * agar film/series langsung jalan tanpa OK remote.
     */
    private fun wrapperIframeBridgeJs(): String = """
          function __wuFrame(){ return document.getElementById("wuEmbed"); }
          function __wuPost(msg){
            try {
              var f = __wuFrame();
              if (f && f.contentWindow) f.contentWindow.postMessage(msg, "*");
            } catch (ex) {}
          }
          window.addEventListener("message", function(e){
            var d = e && e.data;
            if (!d || typeof d !== "object") return;
            if (d.type === "__wuQualities") {
              try { WebunimePlayback.onQualities(JSON.stringify(d)); } catch (ex) {}
            }
            if (d.type === "__wuProgress") {
              var p = Number(d.p || d.position || 0);
              var dur = Number(d.d || d.duration || 0);
              if (isFinite(p) && p > 0) window.__wuClock = {p:p,d:dur||0};
              try { WebunimePlayback.onProgress(p, dur || 0); } catch (ex) {}
            }
            if (d.type === "__wuPlayState") {
              try {
                if (d.playing) {
                  window.__wuPlaying = true;
                  WebunimePlayback.onPlay();
                } else {
                  window.__wuPlaying = false;
                  WebunimePlayback.onPause();
                }
              } catch (ex) {}
            }
            if (d.type === "__wuEnded") {
              try { WebunimePlayback.onEnded(); } catch (ex) {}
            }
          });
          window.__wuRequestQualities = function(){ __wuPost("__wuGetQualities"); };
          window.__wuSetQuality = function(idx){ __wuPost({type:"__wuSetQuality",index:idx}); };
          window.__wuSeekBy = function(delta){ __wuPost({type:"__wuSeekBy",delta:delta}); };
          window.__wuSeekTo = function(t){ __wuPost({type:"__wuSeekTo",time:t}); };
          window.__wuT0 = Date.now();
          window.__wuGetClock = function(){
            var elapsed = Math.max(0, (Date.now() - (window.__wuT0 || Date.now())) / 1000);
            if (window.__wuClock && window.__wuClock.p > 0) return window.__wuClock;
            return {p: elapsed, d: 0};
          };
          window.__wuPlay = function(){ __wuPost("__wuPlay"); };
          window.__wuPause = function(){ __wuPost("__wuPause"); };
          window.__wuToggle = function(){ __wuPost("__wuToggle"); };
          // Kick autoplay: ulang sampai frame anak melapor playing.
          (function autoKick(){
            var n = 0;
            function kick(){
              n++;
              if (window.__wuPlaying) return;
              try { window.__wuPlay(); } catch (e) {}
              if (n < 30) setTimeout(kick, n < 10 ? 350 : 700);
            }
            var f = __wuFrame();
            if (f) f.addEventListener("load", function(){ setTimeout(kick, 250); });
            setTimeout(kick, 600);
            setTimeout(kick, 1400);
            setTimeout(kick, 2800);
          })();
    """.trimIndent()

    /** Wrapper iframe TurboVIP (parent = playeriframe.sbs). */
    fun turboWrapperHtml(embedUrl: String): String = """
        <!DOCTYPE html><html><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <style>
        html,body{margin:0;padding:0;height:100%;width:100%;background:#000;overflow:hidden}
        iframe#wuEmbed{
          border:0!important;outline:0!important;box-shadow:none!important;
          margin:0!important;padding:0!important;
          width:100vw!important;height:100vh!important;display:block;
          background:#000!important;
        }
        </style></head>
        <body>
        <iframe id="wuEmbed" src="$embedUrl" allow="autoplay; fullscreen; encrypted-media"
        allowfullscreen scrolling="no"></iframe>
        <script>
        (function(){
${wrapperIframeBridgeJs()}
        })();
        </script>
        </body></html>
    """.trimIndent()

    /** Response kosong untuk memblok iklan/popup di level jaringan. */
    private fun blockedResponse(): WebResourceResponse =
        WebResourceResponse(
            "text/plain",
            "utf-8",
            200,
            "OK",
            mapOf("Access-Control-Allow-Origin" to "*"),
            ByteArrayInputStream(ByteArray(0))
        )

    private fun hostOf(url: String): String =
        runCatching { java.net.URI(url).host?.lowercase() }.getOrNull().orEmpty()

    private fun pickReferer(host: String): String = when {
        host.contains("playeriframe") || host.contains("videonode") ->
            "https://tv12.lk21official.cc/"
        isCastHost(host) -> "https://$host/"
        host.contains("hownetwork") -> "https://playeriframe.sbs/"
        host.contains("abyss") || host.contains("iamcdn") || host.contains("short.icu") ->
            "https://abyssplayer.com/"
        host.contains("turboviplay") || host.contains("turbosplayer") ||
            host.contains("tiktokcdn") || host.contains("sptvp") ||
            host.contains("googleusercontent") -> "https://turbovidhls.com/"
        host.contains("turbovid") || host.contains("emturbo") || host.contains("emturbovid") ->
            "https://playeriframe.sbs/"
        host.contains("playcdn") || host.contains("p2pplay") -> "https://videonode.de/"
        else -> "https://playeriframe.sbs/"
    }

    /** Header upstream ala buildUpstreamHeaders() web. */
    private fun buildHeaders(url: String, request: WebResourceRequest?): Map<String, String> {
        val host = hostOf(url)
        val headers = linkedMapOf(
            "User-Agent" to UA,
            "Accept" to (request?.requestHeaders?.get("Accept") ?: "*/*"),
            "Referer" to pickReferer(host),
            "Accept-Language" to "id-ID,id;q=0.9,en;q=0.8",
        )

        request?.requestHeaders?.get("Range")?.let { headers["Range"] = it }

        // Cast (gn1r5n): validasi embed lewat X-Embed-* (bukan Origin browser)
        if (isCastHost(host)) {
            headers["Origin"] = "https://$host"
            headers["Referer"] = "https://playeriframe.sbs/"
            headers["X-Embed-Origin"] = "playeriframe.sbs"
            headers["X-Embed-Referer"] = "https://playeriframe.sbs/"
            headers["X-Embed-Parent"] = "https://playeriframe.sbs/"
        }
        if (host.contains("abyss") || host.contains("iamcdn") || host.contains("short.icu")) {
            headers["Origin"] = "https://abyssplayer.com"
            headers["Referer"] = "https://abyssplayer.com/"
        }
        // GCS Hydrax: pakai Referer abyssplayer, bukan asing
        if (host.contains("storage.googleapis.com")) {
            headers["Referer"] = "https://abyssplayer.com/"
            headers["Origin"] = "https://abyssplayer.com"
        }

        CookieManager.getInstance().getCookie(url)?.let { if (it.isNotBlank()) headers["Cookie"] = it }
        return headers
    }

    /**
     * Intercept request WebView. Kembalikan null agar WebView menangani sendiri.
     */
    fun intercept(request: WebResourceRequest): WebResourceResponse? {
        val url = request.url.toString()
        if (!url.startsWith("http")) return null
        if (isAdRequest(url)) return blockedResponse()
        if (!isManaged(url)) return null
        // Segmen media (1080p ~beberapa MB) jangan lewat OkHttp:
        // shouldInterceptRequest serial + tanpa Content-Length → buffer underrun / ngadat.
        if (isHeavyMedia(url, request)) return null
        // POST tak punya body di WebResourceRequest → biarkan WebView menangani
        if (!request.method.equals("GET", ignoreCase = true)) return null
        // /iframe3/ + /api.php harus Chromium murni (OkHttp sering 403 Cloudflare).
        if (isVideonodeChromiumOnly(url)) return null

        return runCatching {
            val reqBuilder = Request.Builder().url(url)
            buildHeaders(url, request).forEach { (k, v) -> reqBuilder.header(k, v) }
            val response = client.newCall(reqBuilder.build()).execute()

            val contentType = response.header("Content-Type") ?: "application/octet-stream"
            val isHtml = contentType.contains("text/html", ignoreCase = true)

            val respHeaders = linkedMapOf<String, String>("Access-Control-Allow-Origin" to "*")
            response.header("Content-Range")?.let { respHeaders["Content-Range"] = it }
            response.header("Accept-Ranges")?.let { respHeaders["Accept-Ranges"] = it }
            response.header("Content-Length")?.let { respHeaders["Content-Length"] = it }

            if (isHtml) {
                val html = response.body?.string().orEmpty()
                response.close()
                // Sanitasi penuh untuk semua host (termasuk Hydrax/abyss), persis
                // seperti versi web: spoof fuckAdBlock, hapus pesan "AdBlock/Sandbox",
                // ganti handler overlay → jwplayer().play(), kosongkan popups.
                // Anti-embed "What are you doing here?" sudah aman karena abyss
                // dimuat di dalam iframe (top !== self).
                val outHtml = sanitizeHtml(html, url)
                WebResourceResponse(
                    "text/html",
                    "utf-8",
                    200,
                    "OK",
                    respHeaders,
                    ByteArrayInputStream(outHtml.toByteArray(Charsets.UTF_8))
                )
            } else {
                val (mime, charset) = splitContentType(contentType)
                val code = if (response.code in 100..599) response.code else 200
                val stream = response.body?.byteStream() ?: ByteArrayInputStream(ByteArray(0))
                WebResourceResponse(
                    mime,
                    charset,
                    code,
                    response.message.ifBlank { "OK" },
                    respHeaders,
                    stream
                )
            }
        }.getOrNull()
    }

    /** Halaman/API resolve wrapper baru — jangan lewat OkHttp. */
    private fun isVideonodeChromiumOnly(url: String): Boolean {
        val u = url.lowercase()
        if (!u.contains("videonode.") && !u.contains("playeriframe.")) return false
        return u.contains("/api.php") || u.contains("/iframe3/")
    }

    /**
     * True untuk payload video/audio besar. Playlist (.m3u8) dan HTML/JS tetap di-intercept
     * supaya Referer/sanitasi Hydrax jalan.
     */
    private fun isHeavyMedia(url: String, request: WebResourceRequest): Boolean {
        val u = url.lowercase()
        if (heavyMediaPath.containsMatchIn(u)) return true
        val isPlaylistOrPage = u.contains(".m3u8") ||
            u.contains(".html") ||
            u.contains(".js") ||
            u.contains(".css") ||
            u.contains(".json") ||
            u.contains(".vtt") ||
            u.contains(".srt")
        if (isPlaylistOrPage) return false
        if (u.contains("storage.googleapis.com") ||
            u.contains("tiktokcdn") ||
            u.contains("morphify") ||
            u.contains("abysscdn") ||
            u.contains("sptvp")
        ) return true
        // Segmen Hydrax tanpa ekstensi (short.icu / iamcdn). Range request yang
        // lewat OkHttp bikin 720p dan 1080p underrun. Halaman utama tetap di-intercept.
        if (request.isForMainFrame) return false
        val accept = request.requestHeaders["Accept"].orEmpty().lowercase()
        val hasRange = request.requestHeaders.keys.any { it.equals("Range", ignoreCase = true) }
        if (hasRange) return true
        return accept.startsWith("video/") || accept.startsWith("audio/")
    }

    private fun splitContentType(ct: String): Pair<String, String?> {
        val parts = ct.split(";")
        val mime = parts.firstOrNull()?.trim()?.ifBlank { "application/octet-stream" }
            ?: "application/octet-stream"
        val charset = parts.drop(1)
            .map { it.trim() }
            .firstOrNull { it.startsWith("charset=", ignoreCase = true) }
            ?.substringAfter("=")?.trim()
        return mime to charset
    }

    // ---- Sanitasi HTML (port dari sanitizeHtml() web, tanpa URL rewriting) ----

    private fun sanitizeHtml(htmlIn: String, url: String): String {
        var out = htmlIn

        out = out.replace(
            Regex("""<meta[^>]+http-equiv=["']?Content-Security-Policy["']?[^>]*>""", RegexOption.IGNORE_CASE),
            ""
        )
        out = out.replace(
            Regex("""if\s*\(\s*window\.self\s*===\s*window\.top\s*\)\s*\{[\s\S]*?\}""", RegexOption.IGNORE_CASE),
            "/* top-check disabled */"
        )
        out = out.replace(Regex("""top\.location\s*==\s*self\.location"""), "false")
        out = out.replace(Regex("""self\.location\s*==\s*top\.location"""), "false")
        out = out.replace(
            Regex("""function\s+devtoolIsOpening\s*\(\s*\)\s*\{[\s\S]*?\}\s*devtoolIsOpening\s*\(\s*\)\s*;?""", RegexOption.IGNORE_CASE),
            "/* anti-devtools disabled */"
        )
        // playcdn P2P: matikan trap debugger + hapus overlay iklan klik
        out = out.replace(
            Regex("""<script[^>]*>\s*function\s+devtoolIsOpening[\s\S]*?</script>""", RegexOption.IGNORE_CASE),
            "<!-- anti-devtools removed -->"
        )
        out = out.replace(
            Regex("""<a\b[^>]*\bid=["']overlay["'][^>]*>[\s\S]*?</a>""", RegexOption.IGNORE_CASE),
            ""
        )
        // Cast SPA: path harus mengandung /e/
        out = out.replace(
            Regex("""path\.indexOf\(\s*['"]/e/['"]\s*\)\s*!==\s*0"""),
            "path.indexOf('/e/') < 0"
        )
        // Overlay iklan klik-untuk-mulai
        out = out.replace(
            Regex("""<a\b[^>]*\bid=["']uyeouyeo["'][^>]*>[\s\S]*?</a>""", RegexOption.IGNORE_CASE),
            ""
        )
        // playcdn: init_core butuh global data={id} — tanpa ini layar hitam / "Video not found"
        if (hostOf(url).contains("playcdn")) {
            val id = try {
                val u = java.net.URI(url)
                val q = u.query?.split("&")?.mapNotNull { p ->
                    val kv = p.split("=", limit = 2)
                    if (kv.size == 2 && kv[0] == "id") kv[1] else null
                }?.firstOrNull()
                q ?: u.path.split("/").lastOrNull { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }
            if (!id.isNullOrBlank() &&
                !Regex("""\bvar\s+data\s*=""").containsMatchIn(out) &&
                !Regex("""\bwindow\.data\s*=""").containsMatchIn(out)
            ) {
                val safeId = id
                    .replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                    .replace("</", "<\\/")
                val inject =
                    """<script data-webunime-p2p-data>window.data={id:"$safeId"};var data=window.data;</script>"""
                out = if (Regex("""init_core\.js""", RegexOption.IGNORE_CASE).containsMatchIn(out)) {
                    out.replace(
                        Regex("""(<script[^>]+init_core\.js[^>]*>\s*</script>)""", RegexOption.IGNORE_CASE),
                        "$inject\n$1"
                    )
                } else {
                    inject + out
                }
            }
        }
        // Hydrax: matikan deteksi extension + ganti handler overlay → langsung play
        out = out.replace(
            Regex("""const\s+isUseExtension\s*=\s*[^;]+;"""),
            "const isUseExtension = false;"
        )
        out = replaceHydraxOverlayHandler(
            out,
            "try{if(overlay){overlay.onclick=null;overlay.ontouchend=null;overlay.remove();}}catch(e){}" +
                "try{if(typeof jwplayer!=\"undefined\"&&typeof jwplayer().play==\"function\")jwplayer().play();}catch(e){}"
        )
        out = out.replace(Regex("""jwplayer\s*\(\s*\)\s*\.\s*remove\s*\(\s*\)""", RegexOption.IGNORE_CASE), "void 0")
        out = out.replace(Regex("""track\.window\s*>=\s*2"""), "false")
        out = out.replace(Regex("""track\.window\s*>\s*1"""), "false")
        out = out.replace(
            Regex("""window\.abyssConfig\s*=\s*\{popups:\s*\[[^\]]*\]\}"""),
            "window.abyssConfig={popups:[]}"
        )
        out = out.replace(Regex("""urls\s*=\s*\[[^\]]*decafeligiblyhad[^\]]*\]""", RegexOption.IGNORE_CASE), "urls=[]")
        out = out.replace(
            Regex("""Due to certain reasons\s*\(AdBlock/Sandbox\)[\s\S]{0,280}?try again\.""", RegexOption.IGNORE_CASE),
            ""
        )
        // Beacon Cloudflare
        out = out.replace(Regex("""<script[^>]*cloudflareinsights[^>]*>[\s\S]*?</script>""", RegexOption.IGNORE_CASE), "")
        out = out.replace(Regex("""/cdn-cgi/rum[^"'\s]*""", RegexOption.IGNORE_CASE), "#")
        out = out.replace(
            Regex("""<script[^>]*/cdn-cgi/challenge-platform[^>]*>[\s\S]*?</script>""", RegexOption.IGNORE_CASE),
            ""
        )

        val shim = clientShim(url)
        val headMatch = Regex("""<head[^>]*>""", RegexOption.IGNORE_CASE).find(out)
        out = if (headMatch != null) {
            val insertAt = headMatch.range.last + 1
            out.substring(0, insertAt) + "\n" + shim + out.substring(insertAt)
        } else {
            "$shim\n$out"
        }
        return out
    }

    /** Ganti arrow fn `const name = () => { ... }` dengan brace-matching. */
    private fun replaceConstArrowFn(html: String, name: String, body: String): String {
        val re = Regex("""const\s+$name\s*=\s*\(\s*\)\s*=>\s*\{""")
        val m = re.find(html) ?: return html
        var i = m.range.last + 1
        var depth = 1
        while (i < html.length && depth > 0) {
            when (html[i]) {
                '{' -> depth++
                '}' -> depth--
            }
            i++
        }
        var end = i
        if (end < html.length && html[end] == ';') end++
        return html.substring(0, m.range.first) + "const $name = () => {$body};" + html.substring(end)
    }

    /** Hydrax mengacak nama handler overlay (sbM / vSRe / …). */
    private fun replaceHydraxOverlayHandler(html: String, body: String): String {
        val re = Regex("""const\s+(\w+)\s*=\s*\(\s*\)\s*=>\s*\{\s*const\s+url\s*=\s*urls\.shift\(\)""")
        val m = re.find(html) ?: return replaceConstArrowFn(html, "sbM", body)
        return replaceConstArrowFn(html, m.groupValues[1], body)
    }

    /**
     * Shim klien: spoof referrer (Cast/Turbo), blokir popup, paksa play
     * (Hydrax/Cast/Turbo). Tanpa URL rewriting (request di-handle di intercept).
     */
    private fun clientShim(url: String): String {
        val host = hostOf(url)
        val isAbyss = host.contains("abyss") || host.contains("iamcdn") || host.contains("short.icu")
        val isCast = isCastHost(host)
        val isTurbo = host.contains("turbo")
        val isP2p = host.contains("playcdn") || host.contains("p2pplay")

        return """
<script data-webunime-shim>
(function(){
  var IS_ABYSS=$isAbyss, IS_CAST=$isCast, IS_TURBO=$isTurbo, IS_P2P=$isP2p;

  // ---- Kontrol play/pause eksplisit untuk remote TV (tombol OK) ----
  // Membaca status asli player lalu pause()/play(). Flag __wuUserPaused
  // mencegah loop "paksa play" di bawah melanjutkan pemutaran setelah dijeda.
  window.__wuUserPaused=false;
  function __wuVideo(){ try{return document.querySelector("video");}catch(e){return null;} }
  function __wuJw(){ try{ if(typeof jwplayer==="function"){ var p=jwplayer(); if(p&&typeof p.getState==="function") return p; } }catch(e){} return null; }
  function __wuIsPlaying(){ var v=__wuVideo(); if(v) return !v.paused && !v.ended; var jp=__wuJw(); if(jp){ var s=jp.getState(); return s==="playing"||s==="buffering"; } return false; }
  function __wuClickPlayUi(){
    try{
      var sels=["#overlay",".jw-icon-display",".jw-display-icon-display",".jw-display-icon-container",
        ".vjs-big-play-button","button.vjs-big-play-button","[aria-label='Play']","[aria-label*='Play' i]",
        "[class*='big-play']","[class*='play-button']"];
      for(var i=0;i<sels.length;i++){
        var el=document.querySelector(sels[i]);
        if(!el) continue;
        try{ el.click(); }catch(e){}
      }
    }catch(e){}
  }
  function __wuForceVideoPlay(){
    try{
      var v=__wuVideo();
      if(!v) return;
      v.volume=1;
      var go=function(){ try{ v.muted=false; v.volume=1; }catch(e){} };
      var p=v.play();
      if(p&&typeof p.then==="function"){
        p.then(go).catch(function(){
          try{
            v.muted=true;
            var p2=v.play();
            if(p2&&typeof p2.then==="function"){
              p2.then(function(){ setTimeout(go, 400); }).catch(function(){});
            }else{ setTimeout(go, 400); }
          }catch(e){}
        });
      }else{ go(); }
    }catch(e){}
  }
  window.__wuPlay=function(){
    if(window.__wuHoldPlay) return;
    window.__wuUserPaused=false;
    // Sedang mengisi buffer: panggilan play() berulang (kick autoplay) mengosongkan
    // buffer dan bikin 720p/1080p macet. Biarkan JW selesai buffering.
    try{
      var jp0=__wuJw();
      var st0=jp0&&typeof jp0.getState==="function"?jp0.getState():"";
      if(st0==="playing"||st0==="buffering") return;
    }catch(e){}
    __wuClickPlayUi();
    try{var jp=__wuJw(); if(jp){ try{jp.play(true);}catch(e){ try{jp.play();}catch(e2){} } }}catch(e){}
    try{ var jp2=typeof __wuJwAny==="function"?__wuJwAny():null; if(jp2&&jp2!==__wuJw()){ try{jp2.play(true);}catch(e){ try{jp2.play();}catch(e2){} } } }catch(e){}
    __wuForceVideoPlay();
    // Jangan laporkan onPlay di sini — hanya event play/playing asli,
    // supaya kick autoplay parent tidak berhenti terlalu dini.
    try{ if(typeof window.__wuHidePlayerUi==="function") setTimeout(window.__wuHidePlayerUi, 1200); }catch(e){}
  };
  window.__wuPause=function(){ window.__wuUserPaused=true; try{var jp=__wuJw(); if(jp) jp.pause();}catch(e){} try{var v=__wuVideo(); if(v) v.pause();}catch(e){} try{ if(typeof window.__wuShowPlayerUi==="function") window.__wuShowPlayerUi(); }catch(e){} try{ if(window.parent&&window.parent!==window){ window.parent.postMessage({type:"__wuPlayState",playing:false},"*"); }else{ WebunimePlayback.onPause(); } }catch(e){} };
  window.__wuToggle=function(){ if(__wuIsPlaying()) window.__wuPause(); else window.__wuPlay(); };
  // Frame anak (Turbo/Hydrax iframe): bridge ke parent — @JavascriptInterface tidak lintas-origin.
  function __wuNotifyEnded(){
    try{
      if(window.parent&&window.parent!==window){
        window.parent.postMessage({type:"__wuEnded"},"*");
      }else{
        WebunimePlayback.onEnded();
      }
    }catch(e){}
  }
  function __wuNotifyProgress(p,d){
    p=Number(p)||0; d=Number(d)||0;
    try{
      if(window.parent&&window.parent!==window){
        window.parent.postMessage({type:"__wuProgress",p:p,d:d},"*");
      }else{
        WebunimePlayback.onProgress(p,d);
      }
    }catch(e){}
  }
  // Seek dari remote TV (app ambil alih D-pad). Satu panggilan = satu seek,
  // menghindari stuck dari keyboard bawaan JW (±5 dtk per event).
  window.__wuSeekBy=function(delta){
    delta=Number(delta)||0;
    if(!delta) return;
    try{
      var jp=__wuJw();
      if(jp&&typeof jp.getPosition==="function"&&typeof jp.seek==="function"){
        var st=typeof jp.getState==="function"?jp.getState():"";
        if(st==="idle"||st==="complete"||st==="") return;
        var pos=jp.getPosition()||0;
        var dur=typeof jp.getDuration==="function"?jp.getDuration():0;
        if(!(dur>0) || !isFinite(dur)) return;
        var next=Math.max(0,Math.min(dur-0.35,pos+delta));
        jp.seek(next);
        try{ if(typeof window.__wuShowPlayerUi==="function") window.__wuShowPlayerUi(); }catch(e){}
        return;
      }
    }catch(e){}
    try{
      var v=__wuVideo();
      if(v && v.readyState>=2){
        var n=v.currentTime+delta;
        var d=v.duration||0;
        if(d>0&&isFinite(d)) n=Math.max(0,Math.min(d-0.25,n));
        else n=Math.max(0,n);
        v.currentTime=n;
      }
    }catch(e){}
  };
  window.__wuSeekTo=function(t){
    t=Number(t);
    if(!isFinite(t)||t<0) return;
    try{
      var jp=__wuJw();
      if(jp&&typeof jp.seek==="function"){
        var dur=typeof jp.getDuration==="function"?jp.getDuration():0;
        var n=t;
        if(dur>0&&isFinite(dur)) n=Math.max(0,Math.min(dur-0.35,t));
        jp.seek(n);
        try{ if(typeof window.__wuShowPlayerUi==="function") window.__wuShowPlayerUi(); }catch(e){}
        return;
      }
    }catch(e){}
    try{
      var v=__wuVideo();
      if(v){
        var d=v.duration||0;
        var n=t;
        if(d>0&&isFinite(d)) n=Math.max(0,Math.min(d-0.25,t));
        v.currentTime=n;
      }
    }catch(e){}
  };
  window.__wuGetClock=function(){
    try{
      var jp=__wuJw();
      if(jp&&typeof jp.getPosition==="function"){
        return {p:jp.getPosition()||0,d:(typeof jp.getDuration==="function"?jp.getDuration():0)||0};
      }
    }catch(e){}
    try{
      var v=__wuVideo();
      if(v) return {p:v.currentTime||0,d:v.duration||0};
    }catch(e){}
    return {p:0,d:0};
  };
  try{ window.addEventListener("message", function(e){ var d=e&&e.data; if(d==="__wuToggle") window.__wuToggle(); else if(d==="__wuPlay") window.__wuPlay(); else if(d==="__wuPause") window.__wuPause(); else if(d==="__wuGetQualities"){ try{window.__wuReportQualities();}catch(ex){} } else if(d==="__wuShowUi"){ try{ if(typeof window.__wuShowPlayerUi==="function") window.__wuShowPlayerUi(); }catch(ex){} } else if(d&&typeof d==="object"&&d.type==="__wuSetQuality"){ try{window.__wuSetQuality(d.index);}catch(ex){} } else if(d&&typeof d==="object"&&d.type==="__wuSeekBy"){ try{window.__wuSeekBy(d.delta);}catch(ex){} } else if(d&&typeof d==="object"&&d.type==="__wuSeekTo"){ try{window.__wuSeekTo(d.time);}catch(ex){} } }); }catch(e){}

  // ---- Kualitas / resolusi (JWPlayer) untuk remote TV ----
  function __wuJwAny(){
    try{ if(typeof jwplayer==="function"){ var p=jwplayer("video_player"); if(p&&typeof p.getQualityLevels==="function") return p; } }catch(e){}
    return __wuJw();
  }
  window.__wuCollectQualities=function(){
    var jp=__wuJwAny();
    if(!jp||typeof jp.getQualityLevels!=="function") return {levels:[],current:-1};
    var levels=jp.getQualityLevels()||[];
    var cur=typeof jp.getCurrentQuality==="function"?jp.getCurrentQuality():-1;
    var out=[];
    for(var i=0;i<levels.length;i++){
      var l=levels[i]||{};
      var label=l.label||(l.height?String(l.height)+"p":(l.width?String(l.width)+"w":("Quality "+(i+1))));
      out.push({i:i,label:String(label),active:i===cur});
    }
    return {levels:out,current:cur};
  };
  window.__wuReportQualities=function(){
    var data=window.__wuCollectQualities();
    data.type="__wuQualities";
    // Frame anak (Hydrax iframe): HANYA postMessage ke parent.
    // Jangan panggil WebunimePlayback di sini — parent bridge yang memanggil,
    // supaya dialog kualitas tidak muncul 2x.
    try{
      if(window.parent && window.parent!==window){
        window.parent.postMessage(data,"*");
        return;
      }
    }catch(e){}
    try{ WebunimePlayback.onQualities(JSON.stringify(data)); }catch(e){}
  };
  window.__wuSetQuality=function(idx){
    try{
      var jp=__wuJwAny();
      if(!jp||typeof jp.setCurrentQuality!=="function") return;
      idx=Number(idx);
      if(!isFinite(idx)||idx<0) return;
      window.__wuUserQuality=true;
      window.__wuHoldPlay=true;
      try{ if(typeof jp.pause==="function") jp.pause(); }catch(e){}
      try{ jp.setCurrentQuality(idx); }catch(e){}
      // 1080/720 underrun kalau langsung play. Tunggu buffer dulu, lalu lanjut.
      var need=8;
      try{
        var levels=typeof jp.getQualityLevels==="function"?jp.getQualityLevels():[];
        var l=levels[idx]||{};
        var h=Number(l.height)||0;
        var label=String(l.label||"");
        if(h>=1000||/1080|fhd/.test(label)) need=16;
        else if(h>=700||/720/.test(label)) need=12;
      }catch(e){}
      var n=0;
      var iv=setInterval(function(){
        n++;
        try{
          var v=__wuVideo();
          if(!v){ if(n>48){ window.__wuHoldPlay=false; clearInterval(iv); } return; }
          v.preload="auto";
          var ahead=0;
          try{
            if(v.buffered&&v.buffered.length){
              ahead=v.buffered.end(v.buffered.length-1)-(v.currentTime||0);
            }
          }catch(e){}
          if(ahead>=need||n>48){
            clearInterval(iv);
            window.__wuHoldPlay=false;
            if(!window.__wuUserPaused){
              try{ jp.play(); }catch(e){}
              try{ v.play(); }catch(e){}
            }
          }
        }catch(e){ window.__wuHoldPlay=false; clearInterval(iv); }
      }, 250);
    }catch(e){}
  };
  // Hydrax 1080p/720p: setelah stall, browser lanjut play begitu ada beberapa frame →
  // stall lagi tiap beberapa detik. Tahan dulu sampai buffer cukup (mirip ExoPlayer).
  if(IS_ABYSS){ (function(){
    var lastSeekAt=0, holding=false;
    function need(v){ var h=v.videoHeight||0; return h>=1000?15:(h>=700?10:0); }
    function ahead(v){
      try{
        var t=v.currentTime||0, b=v.buffered;
        for(var i=0;b&&i<b.length;i++){ if(b.start(i)<=t+0.5&&b.end(i)>=t) return b.end(i)-t; }
      }catch(e){}
      return 0;
    }
    function hook(v){
      if(v.__wuRebuf) return;
      v.__wuRebuf=true;
      v.addEventListener("seeking",function(){ lastSeekAt=Date.now(); });
      v.addEventListener("waiting",function(){
        if(holding||window.__wuHoldPlay||window.__wuUserPaused) return;
        if(Date.now()-lastSeekAt<4000||(v.currentTime||0)<5) return;
        var n=need(v);
        if(!n) return;
        holding=true;
        window.__wuBufferHold=true;
        window.__wuHoldPlay=true;
        var jp=__wuJw();
        try{ if(jp) jp.pause(); else v.pause(); }catch(e){}
        var k=0;
        var iv=setInterval(function(){
          k++;
          if(!window.__wuUserPaused&&ahead(v)<n&&k<=120) return;
          clearInterval(iv);
          holding=false;
          window.__wuHoldPlay=false;
          if(!window.__wuUserPaused){
            try{ if(jp) jp.play(); }catch(e){}
            try{ v.play(); }catch(e){}
          }
          setTimeout(function(){ window.__wuBufferHold=false; }, 600);
        }, 250);
      });
    }
    var c=0;
    var sv=setInterval(function(){ var v=__wuVideo(); if(v) hook(v); if(++c>240) clearInterval(sv); }, 500);
  })(); }
  // Deteksi <video> → beri tahu app (agar tombol OK beralih ke mode toggle),
  // dan sinkronkan bar judul (hilang saat play, muncul saat pause).
  // Selain event, status paused juga di-POLL agar terlaporkan walau video sudah
  // terlanjur diputar sebelum listener terpasang (kasus Cast auto-resume).
  (function(){ var n=0; var last=null; var jwHooked=false; var sv=setInterval(function(){ n++; var v=__wuVideo();
    if(v && !v.__wuTB){ v.__wuTB=true; try{
      v.addEventListener("play",function(){try{ if(window.parent&&window.parent!==window) window.parent.postMessage({type:"__wuPlayState",playing:true},"*"); else WebunimePlayback.onPlay(); }catch(e){}});
      v.addEventListener("playing",function(){try{ if(window.parent&&window.parent!==window) window.parent.postMessage({type:"__wuPlayState",playing:true},"*"); else WebunimePlayback.onPlay(); }catch(e){}});
      v.addEventListener("pause",function(){try{ if(window.__wuBufferHold) return; if(window.parent&&window.parent!==window) window.parent.postMessage({type:"__wuPlayState",playing:false},"*"); else WebunimePlayback.onPause(); }catch(e){}});
      v.addEventListener("ended",function(){ try{ __wuNotifyEnded(); }catch(e){} });
    }catch(e){} }
    if(v && !window.__wuBufferHold){ var p=v.paused; if(last!==p){ last=p; try{ if(p){ if(window.parent&&window.parent!==window) window.parent.postMessage({type:"__wuPlayState",playing:false},"*"); else WebunimePlayback.onPause(); } else { if(window.parent&&window.parent!==window) window.parent.postMessage({type:"__wuPlayState",playing:true},"*"); else WebunimePlayback.onPlay(); } }catch(e){} } }
    // JWPlayer complete → auto-next episode
    if(!jwHooked){
      try{
        var jp=__wuJwAny();
        if(jp&&typeof jp.on==="function"){
          jwHooked=true;
          jp.on("complete", function(){ try{ __wuNotifyEnded(); }catch(e){} });
          jp.on("time", function(e){
            try{
              var pos=Number(e&&e.position)||0;
              var dur=Number(e&&e.duration)||0;
              if(pos>0) __wuNotifyProgress(pos, dur);
            }catch(ex){}
          });
        }
      }catch(e){}
    }
    // Heartbeat progress (video HTML5) untuk near-end auto-next
    try{
      if(v&&v.currentTime>0){
        __wuNotifyProgress(v.currentTime||0, v.duration||0);
      }
    }catch(e){}
    if(n>2400) clearInterval(sv);
  }, 900); })();
  // TV: sembunyikan tombol play besar / poster JWPlayer yang menutupi layar
  // HANYA saat video benar-benar sedang diputar. Saat pause dibiarkan tampil
  // sebagai indikator. Kontrol play/pause tetap lewat tombol OK.
  (function(){ var c=0; var hv=setInterval(function(){ c++; try{ var v=__wuVideo(); if(v && !v.paused && v.readyState>=2){ var sel=[".jw-display",".jw-display-icon-container",".jw-display-icon-display",".jw-preview","#overlay",".vjs-big-play-button"]; for(var i=0;i<sel.length;i++){ var els=document.querySelectorAll(sel[i]); for(var j=0;j<els.length;j++){ try{els[j].style.setProperty("display","none","important");}catch(e){} } } } }catch(e){} if(c>240) clearInterval(hv); }, 400); })();

  if (IS_CAST || IS_TURBO) {
    try { Object.defineProperty(Document.prototype,"referrer",{configurable:true,get:function(){return "https://playeriframe.sbs/";}}); } catch(e){}
    try { Object.defineProperty(location,"ancestorOrigins",{configurable:true,get:function(){return {length:1,0:"https://playeriframe.sbs/",item:function(){return "https://playeriframe.sbs/";}};}}); } catch(e){}
  }

  if (IS_CAST) {
    var ofetch = window.fetch ? window.fetch.bind(window) : null;
    if (ofetch) {
      window.fetch = function(input, init){
        try { init = init ? Object.assign({}, init) : {}; var h = new Headers(init.headers||{}); h.set("X-Embed-Origin","playeriframe.sbs"); h.set("X-Embed-Referer","https://playeriframe.sbs/"); h.set("X-Embed-Parent","https://playeriframe.sbs/"); init.headers = h; } catch(e){}
        return ofetch(input, init);
      };
    }
    var oset = XMLHttpRequest.prototype.setRequestHeader;
    var oopen = XMLHttpRequest.prototype.open;
    XMLHttpRequest.prototype.open = function(){ this.__wuCast = true; return oopen.apply(this, arguments); };
    XMLHttpRequest.prototype.setRequestHeader = function(k,v){ try { if(this.__wuCast && /^X-Embed-/i.test(String(k))){ if(/Origin/i.test(k)) v="playeriframe.sbs"; if(/Referer/i.test(k)) v="https://playeriframe.sbs/"; if(/Parent/i.test(k)) v="https://playeriframe.sbs/"; } } catch(e){} return oset.call(this,k,v); };
    try { Object.defineProperty(window,"frameElement",{configurable:true,get:function(){return null;}}); } catch(e){}
  }

  function stripOuterAd(){ try { var a=document.getElementById("uyeouyeo"); if(a) a.remove(); } catch(e){} }
  document.addEventListener("DOMContentLoaded", stripOuterAd);
  setTimeout(stripOuterAd, 500);

  // Popup "Lanjutkan menonton?" (P2P #resume_yes, Hydrax .jwpl-notify-custom-continue)
  // tidak bisa difokus remote → klik Lanjutkan otomatis.
  (function autoResume(){ var n=0; var iv=setInterval(function(){ n++; try{ var b=document.querySelector("#resume_yes,.jwpl-notify-custom-continue"); if(b){ b.click(); clearInterval(iv); } }catch(e){} if(n>120) clearInterval(iv); }, 500); })();

  (function blockPopups(){
    var fakeWin={closed:false,close:function(){this.closed=true;},focus:function(){},blur:function(){},opener:null,location:{href:"about:blank",replace:function(){},assign:function(){}},document:{write:function(){},close:function(){}},postMessage:function(){}};
    function fakeOpen(){ try{fakeWin.closed=false;}catch(e){} setTimeout(function(){try{fakeWin.closed=true;}catch(e){}},1200); return fakeWin; }
    try { window.open = fakeOpen; } catch(e){}
    try { Object.defineProperty(window,"open",{configurable:true,writable:true,value:fakeOpen}); } catch(e){}
    function isBlankNav(a){ if(!a) return false; var tgt=(a.getAttribute("target")||"").toLowerCase(); if(tgt==="_blank"||tgt==="_new") return true; var mark=(a.id||"")+" "+(a.className||"")+" "+(a.getAttribute("href")||""); return /uyeouyeo|popup|clickunder|decafeligiblyhad|doubleclick|exoclick|propeller|adsterra/i.test(mark); }
    document.addEventListener("click", function(ev){ var t=ev.target; if(!t) return; var a=t.closest?t.closest("a"):null; if(!isBlankNav(a)) return; ev.preventDefault(); ev.stopPropagation(); if(ev.stopImmediatePropagation) ev.stopImmediatePropagation(); try{fakeOpen();}catch(e){} }, true);
    try { var oClick=HTMLAnchorElement.prototype.click; HTMLAnchorElement.prototype.click=function(){ if(isBlankNav(this)){ try{fakeOpen();}catch(e){} return; } return oClick.apply(this, arguments); }; } catch(e){}
  })();

  if (IS_ABYSS) {
    // Hapus frame/border putih di sekeliling video Hydrax/JWPlayer
    (function injectAbyssCss(){
      try{
        var s=document.createElement("style");
        s.setAttribute("data-webunime-abyss-css","1");
        s.textContent=[
          "html,body{margin:0!important;padding:0!important;background:#000!important;overflow:hidden!important;}",
          "html,body,*,*:before,*:after{outline:none!important;outline-color:transparent!important;}",
          "#player,.jwplayer,.jw-wrapper,.jw-aspect,.jw-media,.jw-preview,video,",
          ".jw-controls,.container,#container,.player{",
          "border:0!important;outline:0!important;box-shadow:none!important;",
          "background:#000!important;}",
          ".jwplayer.jw-flag-focus,.jw-flag-focus,.jwplayer:focus,*:focus{",
          "outline:0!important;border:0!important;border-color:transparent!important;box-shadow:none!important;}",
          /* frame putih: border putih / box-shadow terang di tepi player */
          ".jwplayer,[class*='player'],[id*='player']{",
          "border-color:transparent!important;}",
          "iframe{border:0!important;outline:0!important;}"
        ].join("");
        (document.head||document.documentElement).appendChild(s);
      }catch(e){}
    })();
    try {
      Object.defineProperty(window,"fuckAdBlock",{configurable:true,get:function(){return {onDetected:function(){},onNotDetected:function(cb){try{cb&&cb();}catch(e){}}};},set:function(){}});
      Object.defineProperty(window,"FuckAdBlock",{configurable:true,get:function(){return function(){};},set:function(){}});
    } catch(e){}
    (function guardJwRemove(){ var tries=0; var iv=setInterval(function(){ tries++; try { if(typeof window.jwplayer==="function" && !window.jwplayer.__wuGuard){ var orig=window.jwplayer; function wrap(){ var p=orig.apply(this, arguments); try{ if(p&&typeof p.remove==="function") p.remove=function(){return p;}; }catch(e){} try{ if(p&&typeof p.setup==="function"&&!p.__wuSetupTuned){ p.__wuSetupTuned=true; var oldSetup=p.setup.bind(p); p.setup=function(cfg){ cfg=cfg||{}; try{ var mse=false; try{ mse=typeof window.MediaSource==="function"; }catch(e){} cfg.bufferLength=24; cfg.preload="auto"; if(mse){ cfg.hlshtml=true; cfg.androidhls=false; cfg.hlsjsConfig=Object.assign({maxBufferLength:45,maxMaxBufferLength:90,backBufferLength:20,maxBufferSize:60*1000*1000,maxBufferHole:0.5,nudgeMaxRetry:12,startFragPrefetch:true,maxLoadingDelay:4}, cfg.hlsjsConfig||{}); } else { cfg.hlshtml=false; cfg.androidhls=true; } }catch(e){} return oldSetup(cfg); }; } }catch(e){} return p; } wrap.__wuGuard=true; try{ Object.keys(orig).forEach(function(k){ try{ wrap[k]=orig[k]; }catch(e){} }); }catch(e){} window.jwplayer=wrap; clearInterval(iv); } } catch(e){} if(tries>40) clearInterval(iv); }, 50); })();
    var tries=0; var iv=setInterval(function(){ tries++; try { if(window.abyssConfig) window.abyssConfig.popups=[]; var overlay=document.getElementById("overlay"); if(overlay && tries===6 && !window.__wuUserPaused){ try{overlay.click();}catch(e){} } var st=""; try{ if(typeof window.jwplayer==="function") st=window.jwplayer().getState()||""; }catch(e){} var filling=st==="playing"||st==="buffering"; if(!filling && !window.__wuUserPaused && tries%4===1){ try{ window.__wuPlay(); }catch(e){} } if(st==="playing"||__wuIsPlaying()){ clearInterval(iv); return; } if(st==="buffering"&&tries>6){ clearInterval(iv); return; } } catch(e){} if(tries>40) clearInterval(iv); }, 250);
  }

  if (IS_CAST) {
    var castArmed=false;
    function castTryPlay(){ try { var btn=document.querySelector("button, .vjs-big-play-button, .jw-icon-display, [class*=play], [aria-label*=Play], [aria-label*=play]"); var vid=document.querySelector("video"); try{if(btn) btn.click();}catch(e){} try{ if(vid){ vid.muted=false; vid.volume=1; vid.play(); } }catch(e){} try{ if(typeof jwplayer==="function") jwplayer().play(); }catch(e){} } catch(e){} }
    document.addEventListener("pointerdown", function(){ if(castArmed) return; castArmed=true; castTryPlay(); setTimeout(castTryPlay, 120); }, true);
    // Klik OK dari remote (D-pad) menghasilkan event "click" tepercaya pada
    // tombol verifikasi Cast → lewati gerbang "verify you're a human" & play.
    document.addEventListener("click", function(){ castArmed=true; castTryPlay(); setTimeout(castTryPlay, 200); setTimeout(castTryPlay, 600); }, true);
    // Auto-klik dialog "Resume watching?" (muncul PASCA-verifikasi, bukan anti-bot)
    // karena tombolnya bukan elemen fokus D-pad standar.
    function castDismissResume(){ try{ var bs=document.querySelectorAll("button,[role=button]"); var resume=null, other=null; for(var i=0;i<bs.length;i++){ var t=(bs[i].textContent||"").trim().toLowerCase(); if(t==="resume"){ resume=bs[i]; } else if(t==="start over"){ other=bs[i]; } } var b=resume||other; if(b){ b.click(); return true; } }catch(e){} return false; }
    var ct=0; var civ=setInterval(function(){ ct++; try { var vid=document.querySelector("video"); if(vid && !vid.paused && vid.readyState>=2){ clearInterval(civ); return; } if(!window.__wuUserPaused){ castDismissResume(); if(ct===3||ct===8||ct===14||ct===22) castTryPlay(); } } catch(e){} if(ct>45) clearInterval(civ); }, 400);
  }

  if (IS_TURBO) {
    function turboBoot(){
      try{
        if(typeof enablePlay!=="undefined") enablePlay="yes";
        if(typeof checkDomain!=="undefined") checkDomain=true;
        if(typeof iframePlay!=="undefined") iframePlay=false;
        var pre=document.querySelector(".preloader"); var ready=false;
        try { if(typeof jwplayer==="function"){ var jp=jwplayer("video_player"); if(jp&&typeof jp.getState==="function"){ var st=jp.getState(); if(st&&st!=="idle") ready=true; } } } catch(e){}
        if(!ready && !window.__wuUserPaused && typeof loadPlayer==="function" && typeof urlPlay==="string" && urlPlay){
          try{loadPlayer(urlPlay);}catch(e){}
          if(pre){ try{pre.style.display="none";}catch(e){} }
        }
        if(!window.__wuUserPaused){ try{ window.__wuPlay(); }catch(e){} }
        if(ready || (document.querySelector("video") && document.querySelector("video").readyState>=2)){
          if(pre) pre.style.display="none";
          if(!window.__wuUserPaused){ try{ if(typeof jwplayer==="function") jwplayer("video_player").play(); }catch(e){} try{ window.__wuPlay(); }catch(e){} }
        }
      }catch(e){}
    }
    document.addEventListener("DOMContentLoaded", turboBoot, true);
    setTimeout(turboBoot, 60);
    setTimeout(turboBoot, 350);
    setTimeout(turboBoot, 900);
    setTimeout(turboBoot, 1800);
    // Hapus frame/outline kuning + pastikan full-bleed hitam
    (function injectTurboCss(){
      try{
        var s=document.createElement("style");
        s.setAttribute("data-webunime-turbo-css","1");
        s.textContent=[
          "html,body{margin:0!important;padding:0!important;background:#000!important;overflow:hidden!important;}",
          "html,body,*,*:before,*:after{outline:none!important;outline-color:transparent!important;}",
          "#video_player,.jwplayer,.jw-wrapper,.jw-aspect,.jw-media,.jw-preview,video,",
          ".player,.vjs-tech,#player,.container,#container{border:0!important;box-shadow:none!important;",
          "outline:0!important;background:#000!important;}",
          ".jwplayer.jw-flag-focus,.jw-flag-focus,.jwplayer:focus,*:focus{",
          "outline:0!important;border-color:transparent!important;box-shadow:none!important;}",
          /* frame kuning sering muncul sebagai border kuning / outline kuning */
          "[style*='yellow'],[style*='#ff0'],[style*='#FF0'],[style*='rgb(255, 255, 0)']{",
          "border:0!important;outline:0!important;box-shadow:none!important;}"
        ].join("");
        (document.head||document.documentElement).appendChild(s);
      }catch(e){}
    })();
    // Auto-hide chrome JWPlayer saat playing; muncul lagi saat gesture singkat
    window.__wuShowPlayerUi=function(){
      try{ var jp=__wuJwAny(); if(jp&&typeof jp.setControls==="function") jp.setControls(true); }catch(e){}
      try{ document.querySelectorAll(".jw-controls,.jw-controlbar").forEach(function(el){ el.style.removeProperty("display"); el.style.removeProperty("opacity"); }); }catch(e){}
      clearTimeout(window.__wuHideUiT);
      window.__wuHideUiT=setTimeout(function(){ try{window.__wuHidePlayerUi();}catch(e){} }, 3500);
    };
    window.__wuHidePlayerUi=function(){
      if(window.__wuUserPaused) return;
      try{ var jp=__wuJwAny(); if(jp&&typeof jp.setControls==="function") jp.setControls(false); }catch(e){}
      try{ document.querySelectorAll(".jw-controls,.jw-controlbar,.jw-display").forEach(function(el){ el.style.setProperty("display","none","important"); }); }catch(e){}
    };
    var tt=0; var tiv=setInterval(function(){ tt++; try {
      if(typeof enablePlay!=="undefined") enablePlay="yes";
      if(typeof checkDomain!=="undefined") checkDomain=true;
      if(typeof iframePlay!=="undefined") iframePlay=false;
      var pre=document.querySelector(".preloader"); var ready=false;
      try { if(typeof jwplayer==="function"){ var jp=jwplayer("video_player"); if(jp&&typeof jp.getState==="function"){ var st=jp.getState(); if(st&&st!=="idle") ready=true; } } } catch(e){}
      if(!ready && !window.__wuUserPaused && typeof loadPlayer==="function" && typeof urlPlay==="string" && urlPlay){ try{loadPlayer(urlPlay);}catch(e){} if(pre){ try{pre.style.display="none";}catch(e){} } }
      if(!window.__wuUserPaused){ try{ window.__wuPlay(); }catch(e){} }
      if(__wuIsPlaying()){ if(pre) pre.style.display="none"; setTimeout(function(){try{window.__wuHidePlayerUi();}catch(e){}}, 1500); clearInterval(tiv); return; }
      if(ready || (document.querySelector("video") && document.querySelector("video").readyState>=2)){ if(pre) pre.style.display="none"; if(!window.__wuUserPaused){ try{ if(typeof jwplayer==="function") jwplayer("video_player").play(); }catch(e){} setTimeout(function(){try{window.__wuHidePlayerUi();}catch(e){}}, 2000); } if(tt>12){ clearInterval(tiv); return; } }
      if(typeof play==="function" && tt>6 && !window.__wuUserPaused){ try{play();}catch(e){} }
    } catch(e){} if(tt>40) clearInterval(tiv); }, 500);
  }

  if (IS_P2P) {
    // playcdn.de / p2pplay: hapus overlay iklan, fokus tombol play JW, paksa play seperti TurboVIP
    (function stripP2pOverlay(){
      function nuke(){
        try{
          var o=document.getElementById("overlay");
          if(o&&o.parentNode) o.parentNode.removeChild(o);
        }catch(e){}
      }
      nuke();
      document.addEventListener("DOMContentLoaded", nuke);
      setTimeout(nuke, 200);
      setTimeout(nuke, 800);
      setTimeout(nuke, 1600);
    })();
    function p2pJw(){
      try{
        if(typeof jwplayer==="function"){
          var p=jwplayer("vstr");
          if(p&&typeof p.play==="function") return p;
          p=jwplayer();
          if(p&&typeof p.play==="function") return p;
        }
      }catch(e){}
      return null;
    }
    function p2pFocusPlay(){
      try{
        var sels=[".custom-play-btn",".jw-icon-display",".jw-display-icon-display",".jw-display-icon-container",
          ".jw-icon-playback","[aria-label='Play']","[aria-label*='Play' i]",
          "#player-button-container","#player-button",".player-button"];
        for(var i=0;i<sels.length;i++){
          var el=document.querySelector(sels[i]);
          if(!el) continue;
          try{ el.setAttribute("tabindex","0"); }catch(e){}
          try{ el.focus(); }catch(e){}
          return el;
        }
        var jp=p2pJw();
        if(jp&&typeof jp.getContainer==="function"){
          var c=jp.getContainer();
          if(c){ try{ c.setAttribute("tabindex","0"); c.focus(); }catch(e){} }
        }
      }catch(e){}
      return null;
    }
    function p2pTryPlay(){
      if(window.__wuUserPaused) return false;
      try{
        var o=document.getElementById("overlay");
        if(o){ try{o.click();}catch(e){} try{if(o.parentNode)o.parentNode.removeChild(o);}catch(e){} }
      }catch(e){}
      var focused=p2pFocusPlay();
      try{ if(focused) focused.click(); }catch(e){}
      try{
        var jp=p2pJw();
        if(jp){
          var st=typeof jp.getState==="function"?jp.getState():"";
          if(st==="playing"||st==="buffering"){
            try{WebunimePlayback.onPlay();}catch(e){}
            return true;
          }
          try{ jp.play(true); }catch(e){ try{ jp.play(); }catch(e2){} }
        }
      }catch(e){}
      try{
        var v=document.querySelector("video");
        if(v){
          if(!v.paused&&!v.ended){ try{WebunimePlayback.onPlay();}catch(e){} return true; }
          v.muted=false; v.volume=1; v.play();
        }
      }catch(e){}
      return false;
    }
    window.__wuP2pTryPlay=function(){ p2pTryPlay(); };
    var pt=0; var piv=setInterval(function(){
      pt++;
      try{
        if(p2pTryPlay()){
          // Tetap fokus play icon sebentar bila masih idle (agar OK remote langsung play)
          p2pFocusPlay();
          if(pt>8){ clearInterval(piv); return; }
        }
      }catch(e){}
      if(pt>50) clearInterval(piv);
    }, 400);
    setTimeout(p2pTryPlay, 600);
    setTimeout(p2pTryPlay, 1400);
    setTimeout(p2pTryPlay, 2600);
  }

  // Auto-hide kontrol JWPlayer juga untuk Hydrax saat playing
  if (IS_ABYSS) {
    window.__wuHidePlayerUi=function(){
      if(window.__wuUserPaused) return;
      try{ var jp=__wuJwAny(); if(jp&&typeof jp.setControls==="function") jp.setControls(false); }catch(e){}
      try{ document.querySelectorAll(".jw-controls,.jw-controlbar,.jw-display").forEach(function(el){ el.style.setProperty("display","none","important"); }); }catch(e){}
    };
    window.__wuShowPlayerUi=function(){
      try{ var jp=__wuJwAny(); if(jp&&typeof jp.setControls==="function") jp.setControls(true); }catch(e){}
      clearTimeout(window.__wuHideUiT);
      window.__wuHideUiT=setTimeout(function(){ try{window.__wuHidePlayerUi();}catch(e){} }, 3500);
    };
  }
})();
</script>
""".trimIndent()
    }
}
