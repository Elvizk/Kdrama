package com.megix

import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

// Port de las recetas validadas de StreamLab (`Scraping video/streamlab/sources/`).
// F6 · motchillxz.cc → kvp726: WordPress ophim, HTML plano, sin token y sin Referer.
private const val F6_TAG = "StreamlabF6"
private const val F6_BASE = "https://motchillxz.cc"
// `.xf`/`.xv` redirigen a `.xz` (canónico observado); se aceptan los tres.
private val f6Bases = arrayOf(
    "https://motchillxz.cc",
    "https://motchillxf.cc",
    "https://motchillxv.cc",
)

private data class LabMatch(
    val slug: String,
    val title: String,
    val original: String?,
    var score: Int = 0,
)

// ── Helpers comunes StreamLab (port de core.safe_slug / core.match_score) ──
private const val STREAMLAB_MATCH_THRESHOLD = 85
private val streamlabSlugRegex = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,199}$")

/** Valida un slug del sitio antes de interpolarlo en una URL (`core.safe_slug`). */
private fun safeSlug(slug: String?): String? {
    val s = slug?.trim().orEmpty()
    return s.takeIf { it.isNotEmpty() && ".." !in it && streamlabSlugRegex.matches(it) }
}

/**
 * `core.match_score`: puntúa un match contra alias no vacíos (nunca `"" in key`).
 * Exacto 100, original 95, substring (alias ≥ 2) 85; ajuste por año +5 / −35.
 */
private fun matchScore(
    title: String?,
    original: String?,
    aliases: List<String?>,
    year: Int? = null,
    candidateYear: Int? = null,
): Int {
    val normalizedAliases = mutableListOf<String>()
    for (a in aliases) {
        val n = normKey(a)
        if (n.isNotEmpty() && n !in normalizedAliases) normalizedAliases.add(n)
    }
    if (normalizedAliases.isEmpty()) return 0
    val t = normKey(title)
    val o = normKey(original)
    var score = 0
    if (t.isNotEmpty() && t in normalizedAliases) score = maxOf(score, 100)
    if (o.isNotEmpty() && o in normalizedAliases) score = maxOf(score, 95)
    for (value in listOf(t, o)) {
        if (value.isEmpty()) continue
        for (a in normalizedAliases) {
            if (a.length >= 2 && (a in value || value in a)) {
                score = maxOf(score, 85)
                break
            }
        }
    }
    if (score > 0 && year != null && year > 0 && candidateYear != null && candidateYear > 0) {
        val diff = kotlin.math.abs(candidateYear - year)
        if (diff == 0) score += 5 else if (diff > 1) score -= 35
    }
    return score.coerceIn(0, 100)
}

private val f6TagRegex = Regex("<[^>]+>")
private val f6SpaceRegex = Regex("\\s+")

/** Prueba las bases en orden (`.xz` canónica, luego `.xf`/`.xv`). */
private suspend fun f6Get(path: String): String? {
    for (base in f6Bases) {
        try {
            val response = app.get(base + path, timeout = HTTP_TIMEOUT_MIRROR_SECONDS)
            if (response.code == 200 && response.text.contains("<")) return response.text
        } catch (e: Exception) {
            Log.d(F6_TAG, "GET falló en ${redactUrl(base + path)}: ${e.message}")
        }
    }
    return null
}

private fun f6Text(fragment: String?): String =
    fragment.orEmpty()
        .replace(f6TagRegex, " ")
        .replace(f6SpaceRegex, " ")
        .trim()

private val f6EpisodeSuffix = Regex(
    """\s*[-–|]\s*(?:tập|episode)\s*\d+\s*$""",
    RegexOption.IGNORE_CASE,
)

private val f6AnchorRegex = Regex(
    """<a[^>]+href="(?:https?://[^"/]+)?/phim/([^"/?#]+)"[^>]*>(.*?)</a>""",
    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
)

private val f6OriginalRegex = Regex(
    """class="[^"]*original-title[^"]*"[^>]*>(.*?)</""",
    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
)

private val f6TitleAttrRegex = Regex("title=\"([^\"]*)\"")

private val f6NavSlugs = setOf(
    "phim-moi", "phim-bo", "phim-le", "the-loai", "quoc-gia", "dang-nhap", "dang-ky",
    "gioi-thieu", "lien-he", "tag", "category", "page", "search", "wp-login",
)
private val f6JunkTitles = setOf(
    "the loai", "quoc gia", "phim moi", "phim bo", "phim le", "dang nhap",
)

// Resultados reales: bloque principal `#page-info` (el sidebar/menús también
// enlazan `/phim/{slug}`). Si no está, se quitan `nav/aside` y `list-film`
// (singular; nunca `list-films`).
private val f6PageInfoRegex = Regex(
    """<div[^>]*\bid=["']page-info["'][^>]*>(.*?)(?=<div[^>]*class=["'][^"']*right-content|</main>|<aside\b)""",
    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
)
private val f6NavAsideRegex = Regex(
    """<(?:nav|aside)\b.*?</(?:nav|aside)>""",
    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
)
private val f6ListFilmRegex = Regex(
    """<(?:ul|div)[^>]*class="[^"]*\blist-film\b[^"]*"[^>]*>.*?</(?:ul|div)>""",
    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
)

/** Búsqueda WP compartida por F6 y F7; null si no hay match fiable (umbral 85). */
private suspend fun f6BestMatch(title: String?, originalTitle: String?): LabMatch? {
    val searchHtml = f6Get("/?s=" + quote(title ?: return null)) ?: return null
    val aliases = listOf(title, originalTitle)
    val ranked = f6ParseSearch(searchHtml)
        .map { m -> m.score = matchScore(m.title, m.original, aliases); m }
        .filter { it.score >= STREAMLAB_MATCH_THRESHOLD }
        .sortedByDescending { it.score }
    return ranked.firstOrNull()
}

private val f6SignedMasterRegex = Regex("""signedMasterUrl:\s*"([^"]+)"""")

private val f6ServerTagRegex = Regex(
    """<a[^>]*class="[^"]*streaming-server[^"]*"[^>]*>""",
    RegexOption.IGNORE_CASE,
)

private val f6DataAttrRegex = Regex("(data-[\\w-]+)=\"([^\"]*)\"")

private fun f6ParseSearch(html: String): List<LabMatch> {
    val body = f6PageInfoRegex.find(html)?.groupValues?.get(1)
        ?: f6ListFilmRegex.replace(f6NavAsideRegex.replace(html, " "), " ")
    val seen = HashSet<String>()
    val out = mutableListOf<LabMatch>()
    for (m in f6AnchorRegex.findAll(body)) {
        val slug = m.groupValues[1]
        if (slug in seen || slug in f6NavSlugs) continue
        val inner = m.groupValues[2]
        // Las tarjetas ponen el título en el atributo `title` del <a> y el
        // interior es sólo una imagen, así que se lee el atributo primero.
        val attrTitle = f6TitleAttrRegex.find(m.value)?.groupValues?.get(1)
        val rawTitle = f6Text(attrTitle ?: inner)
        if (rawTitle.isEmpty() || normKey(rawTitle) in f6JunkTitles) continue
        seen.add(slug) // sólo tras validar: el ancla de la imagen va primero y no trae texto
        val end = minOf(m.range.last + 1, body.length)
        val window = inner + body.substring(end, minOf(end + 500, body.length))
        val original = f6OriginalRegex.find(window)?.groupValues?.get(1)
            ?.let(::f6Text)?.takeIf { it.isNotEmpty() }
        val title = f6EpisodeSuffix.replace(rawTitle, "").trim()
            .ifEmpty { slug.replace("-", " ") }
        out.add(LabMatch(slug, title, original))
    }
    return out
}

private fun f6ParseServers(html: String): List<Map<String, String>> =
    f6ServerTagRegex.findAll(html).map { tag ->
        f6DataAttrRegex.findAll(tag.value).associate {
            it.groupValues[1] to it.groupValues[2]
        }
    }.toList()

/**
 * F6: búsqueda por título → ficha → episodio → `data-link` m3u8 del server `sv-0`.
 * Ese server es `kk` (kvp726.com, HLS/TS H.264 1080p) y sirve sin Referer.
 * Los servers `sv-1`/`sv-3` son embeds y `sv-2` es vsmov (F7): se ignoran aquí.
 */
suspend fun CineStreamExtractors.invokeF6(
    title: String?,
    originalTitle: String? = null,
    season: Int? = null,
    episode: Int? = null,
    callback: (ExtractorLink) -> Unit,
) {
    val key = normKey(title)
    if (key.isEmpty()) return

    withTimeout(35_000L) {
        // 1) búsqueda compartida F6/F7 (alias + umbral 85).
        val best = f6BestMatch(title, originalTitle) ?: return@withTimeout
        val slug = safeSlug(best.slug) ?: return@withTimeout

        // 2) episodio: el sitio enumera tap-NN; CloudStream aporta T/E directo.
        // Las películas (season == null) usan el episodio 1.
        val ep = if (season == null) 1 else (episode ?: 1).coerceAtLeast(1)
        // La ficha NO lista los episodios en HTML (se cargan por JS): no se
        // puede filtrar por ahí. Se construye tap-NN y el 404 del sitio es la
        // señal de "sin cobertura" para ese episodio.

        // 3) resolución: sv-0 = kk exacto (sin caer al primer server), `data-link` m3u8.
        val page = f6Get("/phim/$slug/tap-${ep.toString().padStart(2, '0')}-sv-0")
            ?: return@withTimeout
        val servers = f6ParseServers(page)
        if (servers.isEmpty()) {
            Log.d(F6_TAG, "sin streaming-server slug=$slug ep=$ep")
            return@withTimeout
        }
        val chosen = servers.firstOrNull { it["data-server"] == "0" }
        if (chosen == null) {
            Log.d(F6_TAG, "server_rotado: sv-0 ausente (ahora: ${servers.map { it["data-server"] }})")
            return@withTimeout
        }
        val dtype = (chosen["data-type"] ?: "m3u8").lowercase(Locale.ROOT)
        if (dtype != "m3u8") {
            Log.d(F6_TAG, "sv-0 no entrega m3u8 ($dtype)")
            return@withTimeout
        }
        val url = chosen["data-link"]?.takeIf { it.startsWith("http") }
        if (url == null) {
            Log.d(F6_TAG, "sv-0 sin data-link http")
            return@withTimeout
        }

        val serverLabel = chosen["data-source"]?.takeIf { it.isNotBlank() } ?: "kk"
        Log.d(F6_TAG, "match=${best.score} slug=$slug ep=$ep servers=${servers.size}")
        callback.invoke(
            newExtractorLink(
                "F6 - Motchill - $serverLabel - 1080p",
                "F6 - Motchill - $serverLabel - 1080p",
                url,
                INFER_TYPE,
            ) {
                // kvp726 sirve los segmentos sin Referer (verificado en StreamLab).
                // El máster es de una sola rendición 1080p (medido en StreamLab);
                // fijar quality ordena el selector sin peticiones extra.
                quality = Qualities.P1080.value
            }
        )
    }
}

// ── F7 · streamvsmov (PNG+TS, server sv-2 del mismo sitio que F6) ──────
private const val F7_TAG = "StreamlabF7"
private const val F7_PLAYER_REFERER = "https://v1.streamvsmov.com/"

/**
 * Spike: mismo sitio y búsqueda que F6; el `data-link` de sv-2 es una página
 * de player de la que se extrae `signedMasterUrl`. Los segmentos son PNG+TS
 * (IEND + TS pegado): en StreamLab los sirve un proxy con strip; aquí se
 * emiten directos para que ExoPlayer intente su fallback a TS. Si el
 * dispositivo no reproduce, F7 se difiere (ver plan).
 */
suspend fun CineStreamExtractors.invokeF7(
    title: String?,
    originalTitle: String? = null,
    season: Int? = null,
    episode: Int? = null,
    callback: (ExtractorLink) -> Unit,
) {
    val key = normKey(title)
    if (key.isEmpty()) return

    withTimeout(45_000L) {
        val best = f6BestMatch(title, originalTitle) ?: return@withTimeout
        val slug = safeSlug(best.slug) ?: return@withTimeout
        val ep = if (season == null) 1 else (episode ?: 1).coerceAtLeast(1)
        val page = f6Get("/phim/$slug/tap-${ep.toString().padStart(2, '0')}-sv-2")
            ?: return@withTimeout
        val servers = f6ParseServers(page)
        // F7 es exclusivamente sv-2 (streamvsmov): sin fallback a sv-0/otros.
        val chosen = servers.firstOrNull {
            it["data-server"] == "2" && (
                it["data-source"] == "vsmov" ||
                    it["data-link"].orEmpty().contains("streamvsmov.com")
                )
        }
        if (chosen == null) {
            Log.d(F7_TAG, "sin sv-2 vsmov (ahora: ${servers.map { it["data-server"] }})")
            return@withTimeout
        }
        val playerPage = chosen["data-link"]?.takeIf { it.startsWith("http") }
        if (playerPage == null) {
            Log.d(F7_TAG, "sv-2 sin data-link http")
            return@withTimeout
        }
        val playerHtml = try {
            // Como en f7.py: Referer del sitio (base canónica de la receta).
            app.get(playerPage, headers = mapOf("Referer" to "$F6_BASE/"), timeout = HTTP_TIMEOUT_STANDARD_SECONDS).text
        } catch (e: Exception) {
            Log.d(F7_TAG, "player falló: ${e.message}")
            return@withTimeout
        }
        val master = f6SignedMasterRegex.find(playerHtml)?.groupValues?.get(1)
            ?.takeIf { it.startsWith("http") }
        if (master == null) {
            Log.d(F7_TAG, "sin signedMasterUrl en la página vsmov")
            return@withTimeout
        }

        Log.d(F7_TAG, "match=${best.score} slug=$slug ep=$ep")
        callback.invoke(
            newExtractorLink(
                "F7 - Motchill - vsmov - Auto",
                "F7 - Motchill - vsmov - Auto",
                master,
                ExtractorLinkType.M3U8,
            ) {
                // El máster es media playlist de una sola rendición (medido en
                // vivo); resolución sin declarar → "Auto" sin quality forzada.
                headers = mapOf("Referer" to F7_PLAYER_REFERER)
            }
        )
    }
}

// ── F5 · oppadrama.cc → vid.oppadrama.cc (CDN 97bf1) ─────────────────────
private const val F5_TAG = "StreamlabF5"
private const val F5_EMBED_HOST = "https://vid.oppadrama.cc"

private val f5NavSkip = setOf(
    "the-loai", "quoc-gia", "phim-moi", "phim-bo", "phim-le", "dang-nhap",
    "gioi-thieu", "lien-he", "tag", "category", "page", "search", "wp-login",
    "wp-json", "jadwal", "bookmark", "random", "oppabiz",
)

private val f5AnchorRegex = Regex(
    """<a[^>]+href="(?:https?://[^"/]+)?/([a-z0-9][a-z0-9-]{2,})/?"[^>]*>(.*?)</a>""",
    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
)

private val f5EpisodeSuffix = Regex("""-episode-\d+$""", RegexOption.IGNORE_CASE)
private val f5IframeRegex = Regex("""<iframe[^>]+src="([^"]*/e/[^"]+)"[^>]*>""", RegexOption.IGNORE_CASE)
private val f5ShortcodeRegex = Regex("""\[((?:Player|player)[A-Za-z0-9_-]*)\b[^\]]*\]""")
private val f5DataSrcRegex = Regex("""\bdata-src\s*=\s*["']https?://""", RegexOption.IGNORE_CASE)

/** `v2` redirige a `v3` (canónico hoy); se prueban ambos y el dominio raíz. */
private suspend fun f5Get(path: String): String? {
    for (base in arrayOf("https://v3.oppadrama.cc", "https://v2.oppadrama.cc", "https://oppadrama.cc")) {
        try {
            val response = app.get(base + path, timeout = HTTP_TIMEOUT_MIRROR_SECONDS)
            if (response.code == 200 && response.text.contains("<")) return response.text
        } catch (e: Exception) {
            Log.d(F5_TAG, "GET falló en ${redactUrl(base + path)}: ${e.message}")
        }
    }
    return null
}

private fun f5ParseSearch(html: String): List<LabMatch> {
    val seen = HashSet<String>()
    val out = mutableListOf<LabMatch>()
    for (m in f5AnchorRegex.findAll(html)) {
        val slug = f5EpisodeSuffix.replace(m.groupValues[1], "").trim()
        if (slug.isEmpty() || slug in f5NavSkip || !seen.add(slug)) continue
        val title = f6Text(m.groupValues[2]).ifEmpty { slug.replace("-", " ") }
        out.add(LabMatch(slug, title, null))
    }
    return out
}

/**
 * F5: búsqueda WP `?s=` → artículo `{serie}-episode-N` → iframe `/e/{filecode}`
 * → `POST /api/stream` → `streaming_url` HLS/TS H.264 (segmentos `.css`).
 * El token caduca (~1 h): se relee siempre aquí, al resolver el episodio.
 */
suspend fun CineStreamExtractors.invokeF5(
    title: String?,
    originalTitle: String? = null,
    season: Int? = null,
    episode: Int? = null,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit,
) {
    val key = normKey(title)
    if (key.isEmpty()) return

    withTimeout(35_000L) {
        // 1) búsqueda (alias + umbral 85)
        val searchHtml = f5Get("/?s=" + quote(title ?: return@withTimeout)) ?: return@withTimeout
        val aliases = listOf(title, originalTitle)
        val ranked = f5ParseSearch(searchHtml)
            .map { m -> m.score = matchScore(m.title, null, aliases); m }
            .filter { it.score >= STREAMLAB_MATCH_THRESHOLD }
            .sortedByDescending { it.score }
        val best = ranked.firstOrNull() ?: return@withTimeout
        val slug = safeSlug(best.slug) ?: return@withTimeout

        // 2) episodio: las películas (season == null) usan el episodio 1
        val ep = if (season == null) 1 else (episode ?: 1).coerceAtLeast(1)
        var article = f5Get("/$slug-episode-$ep/")
        if (article == null) {
            // El artículo puede no existir: se busca el episodes real en la ficha.
            val series = f5Get("/$slug/") ?: return@withTimeout
            val eps = Regex("""${Regex.escape(slug)}-episode-(\d+)""")
                .findAll(series).mapNotNull { it.groupValues[1].toIntOrNull() }.toSet()
            val chosen = if (ep in eps) ep else (eps.minOrNull() ?: 1)
            article = f5Get("/$slug-episode-$chosen/") ?: return@withTimeout
        }

        // 3) iframe → filecode → API (siempre fresca)
        val embed = f5IframeRegex.find(article)?.groupValues?.get(1)
        if (embed == null) {
            // Shortcode literal del player (`[PlayerX id='…']`) o data-src sin URL
            // resoluble: player roto, se informa en log y no se inventa link.
            val shortcode = f5ShortcodeRegex.find(article)?.groupValues?.get(1)
            if (shortcode != null || f5DataSrcRegex.containsMatchIn(article)) {
                Log.d(F5_TAG, "player_roto slug=$slug ep=$ep player=${shortcode ?: "data-src"}")
            }
            return@withTimeout
        }
        val filecode = embed.trimEnd('/').substringAfterLast('/')
        if (filecode.isBlank()) return@withTimeout
        val response = try {
            app.post(
                "$F5_EMBED_HOST/api/stream",
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "Origin" to F5_EMBED_HOST,
                    "Referer" to "$F5_EMBED_HOST/",
                ),
                json = mapOf(
                    "filecode" to filecode,
                    "device" to "web",
                    "codecs" to listOf("av01.0.09M.10", "hvc1.1.6.L123.B0"),
                ),
                timeout = HTTP_TIMEOUT_STANDARD_SECONDS,
            )
        } catch (e: Exception) {
            Log.d(F5_TAG, "POST api/stream falló: ${e.message}")
            return@withTimeout
        }
        if (response.code != 200) return@withTimeout
        val data = try {
            JSONObject(response.text)
        } catch (e: Exception) {
            Log.d(F5_TAG, "api/stream sin JSON: ${e.message}")
            return@withTimeout
        }
        val url = data.optString("streaming_url").ifBlank { data.optString("url") }
            .takeIf { it.startsWith("http") } ?: return@withTimeout

        // Subtítulos opcionales (en la sonda vinieron null)
        data.optJSONArray("subtitles")?.let { subs ->
            for (i in 0 until subs.length()) {
                val s = subs.optJSONObject(i) ?: continue
                val src = s.optString("url").ifBlank { s.optString("src") }
                if (src.isBlank()) continue
                mySubtitleCallback(
                    s.optString("label").ifBlank { data.optString("default_sub_lang") },
                    src,
                    subtitleCallback,
                    source = "F5",
                    headers = mapOf("Referer" to "$F5_EMBED_HOST/"),
                )
            }
        }

        Log.d(F5_TAG, "match=${best.score} slug=$slug ep=$ep filecode=$filecode")
        callback.invoke(
            newExtractorLink(
                "F5 - OppaDrama - Vidara - Auto (hasta 1080p)",
                "F5 - OppaDrama - Vidara - Auto (hasta 1080p)",
                url,
                INFER_TYPE,
            ) {
                headers = mapOf("Referer" to "$F5_EMBED_HOST/")
                // Máster multi-rendición: ExoPlayer elige; P1080 para ordenar el selector.
                quality = Qualities.P1080.value
            }
        )
    }
}

// ── F3 · framextv.cc (MovieBox MP4/H.264) ──────────────────────────────
private const val F3_TAG = "StreamlabF3"
private const val F3_APP = "https://framextv.app"
private val f3Mirrors = arrayOf(
    "https://api.framextv.app",
    "https://api.framextv.pro",
    "https://api.framextv.tech",
    "https://api.framextv.xyz",
    "https://api.framextv.cc",
)
private val f3FallbackProviders = arrayOf("cobalt", "nebula", "drift")
private val f3Headers = mapOf(
    "Accept" to "application/json, text/plain, */*",
    "Origin" to F3_APP,
    "Referer" to "$F3_APP/",
)

private data class F3Stream(
    val provider: String,
    val url: String,
    val type: String,
    val quality: String,
)

/** Memo de 60 s para que re-resolver el mismo episodio no reconsulte 8 veces. */
private val f3Cache = object {
    private val ttlMs = 60_000L
    private val data = HashMap<String, Pair<Long, List<F3Stream>>>()
    private val lock = Mutex()

    suspend fun get(key: String): List<F3Stream>? = lock.withLock {
        val hit = data[key] ?: return@withLock null
        if (System.currentTimeMillis() - hit.first > ttlMs) {
            data.remove(key)
            null
        } else {
            hit.second
        }
    }

    suspend fun set(key: String, value: List<F3Stream>) = lock.withLock {
        if (data.size >= 64) data.clear()
        data[key] = System.currentTimeMillis() to value
    }
}

private val f3Mutex = Mutex()

private suspend fun f3Request(
    mirror: String,
    tmdb: Int,
    season: Int?,
    ep: Int,
    provider: String?,
): JSONObject? {
    val path = "/api/stream?type=tv&id=$tmdb&season=${season ?: 1}&episode=$ep" +
        (provider?.let { "&provider=$it" } ?: "")
    return try {
        val response = app.get(mirror + path, headers = f3Headers, timeout = HTTP_TIMEOUT_BRIEF_SECONDS)
        if (response.code == 200) JSONObject(response.text) else null
    } catch (e: Exception) {
        Log.d(F3_TAG, "GET falló en ${mirror.removePrefix("https://")}: ${e.message}")
        null
    }
}

private fun f3IsBumper(url: String): Boolean {
    val path = try {
        java.net.URI(url).path.orEmpty().lowercase(Locale.ROOT)
    } catch (e: Exception) {
        return true
    }
    return "/bumper" in path
}

/** `data` ya descargado → mejor stream válido (mp4/hls/m3u8, http, sin bumper). */
private fun f3Pick(data: JSONObject, requestedProvider: String?): F3Stream? {
    val sources = data.optJSONArray("sources") ?: return null
    val actualProvider = data.optString("provider").trim().ifBlank { requestedProvider ?: "default" }
    var best: F3Stream? = null
    var bestScore = -1
    for (i in 0 until sources.length()) {
        val s = sources.optJSONObject(i) ?: continue
        val type = s.optString("type").ifBlank { "mp4" }.lowercase(Locale.ROOT)
        if (type !in setOf("mp4", "hls", "m3u8")) continue
        val url = s.optString("url")
        if (!url.startsWith("http://") && !url.startsWith("https://")) continue
        if (f3IsBumper(url)) continue
        // Máxima calidad, no primer source (v503): el orden del sources[] lo
        // decide el upstream y puede cambiar (Francesca trae 480P+360P). O(n), sin HTTP extra.
        val score = getIndexQuality(s.optString("quality"))
        if (best == null || score > bestScore) {
            bestScore = score
            best = F3Stream(
                provider = actualProvider,
                url = url,
                type = type,
                quality = s.optString("quality"),
            )
        }
    }
    return best
}

private fun f3RecordMeta(
    host: String,
    tag: String,
    data: JSONObject,
    alternates: MutableList<String>,
    errors: MutableList<String>,
) {
    data.optJSONArray("alternates")?.let { arr ->
        for (i in 0 until arr.length()) {
            val a = arr.optString(i).trim()
            if (a.isNotEmpty() && a !in alternates) alternates.add(a)
        }
    }
    when (val errs = data.opt("errors")) {
        is JSONObject -> errs.keys().asSequence().take(4).forEach { k ->
            errors.add("$host/$k: ${errs.optString(k).take(80)}")
        }
        is org.json.JSONArray -> (0 until minOf(4, errs.length())).forEach { i ->
            errors.add("$host/$tag: ${errs.optString(i).take(80)}")
        }
    }
}

private suspend fun f3Collect(tmdb: Int, season: Int?, ep: Int): List<F3Stream> {
    val key = "$tmdb|${season ?: "movie"}|$ep"
    f3Cache.get(key)?.let { return it }
    // single-flight: una sola barrida de mirrors por episodio a la vez
    return f3Mutex.withLock {
        f3Cache.get(key)?.let { return@withLock it }
        val found = linkedMapOf<String, F3Stream>()
        val errors = mutableListOf<String>()
        val alternates = mutableListOf<String>()

        // 1) Ruta principal: llamada default (sin `&provider`).
        for (mirror in f3Mirrors) {
            val host = mirror.removePrefix("https://")
            val data = f3Request(mirror, tmdb, season, ep, null)
            if (data == null) {
                errors.add("$host: red")
                continue
            }
            f3RecordMeta(host, "default", data, alternates, errors)
            val picked = f3Pick(data, null)
            if (picked != null) {
                found[picked.provider] = picked
                break
            }
            if ((data.optJSONArray("sources")?.length() ?: 0) == 0) {
                errors.add("$host/default: vacío")
            } else {
                errors.add("$host/default: sin url/bumper")
            }
        }

        // 2) Fallback: alternates declarados + lista acotada (cobalt/nebula/drift).
        if (found.isEmpty()) {
            val candidates = mutableListOf<String>()
            for (p in alternates + f3FallbackProviders) {
                val name = p.trim()
                if (name.isNotEmpty() && name !in candidates) candidates.add(name)
            }
            outer@ for (prov in candidates) {
                for (mirror in f3Mirrors) {
                    val host = mirror.removePrefix("https://")
                    val data = f3Request(mirror, tmdb, season, ep, prov)
                    if (data == null) {
                        errors.add("$host/$prov: red")
                        continue
                    }
                    f3RecordMeta(host, prov, data, alternates, errors)
                    if ((data.optJSONArray("sources")?.length() ?: 0) == 0) {
                        errors.add("$host/$prov: vacío")
                        continue
                    }
                    val picked = f3Pick(data, prov)
                    if (picked != null) {
                        found[prov] = picked
                        break@outer
                    }
                    errors.add("$host/$prov: sin url/bumper")
                }
            }
        }

        val out = found.values.toList()
        if (out.isEmpty()) {
            Log.d(F3_TAG, "sin streams tv/$tmdb/${season ?: 1}/$ep: ${errors.takeLast(6)}")
        }
        f3Cache.set(key, out)
        Log.d(F3_TAG, "tv/$tmdb/${season ?: 1}/$ep -> ${out.map { it.provider }}")
        out
    }
}

/**
 * F3: `/api/stream?type=tv&id=<tmdb>&season=&episode=[&provider=]` en 5 mirrors.
 * Ruta principal = llamada default; solo si no entrega fuente válida se prueban
 * `alternates` + cobalt/nebula/drift. La `url` ya pasa por el proxy del agregador.
 * Se emite el mejor stream (máxima calidad) sin sustituir el proveedor pedido.
 */
suspend fun CineStreamExtractors.invokeF3(
    tmdbId: Int?,
    season: Int? = null,
    episode: Int? = null,
    callback: (ExtractorLink) -> Unit,
) {
    if (tmdbId == null) return
    withTimeout(45_000L) {
        val ep = (episode ?: 1).coerceAtLeast(1)
        val streams = f3Collect(tmdbId, season, ep)
        streams.forEach { s ->
            val qualityLabel = s.quality.ifBlank { if (s.type == "mp4") "MP4" else "HLS" }
                .lowercase(Locale.ROOT)
            val label = "F3 - Framex - ${s.provider} - $qualityLabel"
            val type = if (s.type.equals("mp4", true)) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
            callback.invoke(newExtractorLink(label, label, s.url, type) {
                headers = mapOf("Origin" to F3_APP, "Referer" to "$F3_APP/")
                quality = getIndexQuality(s.quality)
            })
        }
    }
}

// ── F8 · bingebang.sx (RETIRADO del registro en v512; código dormido) ──
private const val F8_TAG = "StreamlabF8"
private const val F8_HTTP_TIMEOUT_SECONDS = HTTP_TIMEOUT_STANDARD_SECONDS
private const val F8_PIPELINE_TIMEOUT_MS = 15_000L
private val f8Bases = arrayOf("https://bingebang.sx", "https://bingebang.st")
private const val F8_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
    "(KHTML, like Gecko) Chrome/155.0.0.0 Safari/537.36"

private val f8KRegex = Regex("""k\s*=\s*\[([0-9,\s]+)\]""")
private val f8DRegex = Regex("""d\s*=\s*\[([0-9,\s]+)\]""")
private val f8TicketRegex = Regex("""ticket:\s*"([^"]+)"""")
private val f8EncRegex = Regex(""""enc"\s*:\s*"([^"]+)"""")

// Constantes del cifrado (waelum.js): k (7 B) y v (32 B).
private val f8K = intArrayOf(199, 71, 13, 231, 255, 68, 237)
private val f8V = intArrayOf(
    254, 34, 63, 133, 200, 39, 217, 246, 38, 61, 129, 201, 32, 213, 242, 37,
    62, 132, 206, 33, 218, 166, 126, 57, 129, 205, 113, 137, 247, 37, 53, 209,
)

private fun sha256(data: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(data)

/** Config XOR de la página play: arrays `k=[...]` y `d=[...]` → texto claro. */
private fun f8DecryptXor(html: String): String? {
    val key = f8KRegex.find(html)?.groupValues?.get(1)
        ?.split(",")?.mapNotNull { it.trim().toIntOrNull() }
    val data = f8DRegex.find(html)?.groupValues?.get(1)
        ?.split(",")?.mapNotNull { it.trim().toIntOrNull() }
    if (key.isNullOrEmpty() || data.isNullOrEmpty()) return null
    val out = ByteArray(data.size) { i -> (data[i] xor key[i % key.size]).toByte() }
    return out.toString(Charsets.UTF_8)
}

/**
 * Payload ChaCha-like: 16 B IV || ciphertext; keystream = sha256 por bloque.
 * Sin `enc` devuelve el body tal cual (como el `f8.py` original).
 */
private fun f8DecryptPayload(body: String, ticket: String): String {
    val enc = f8EncRegex.find(body)?.groupValues?.get(1) ?: return body
    val padded = enc + "=".repeat((4 - enc.length % 4) % 4)
    val raw = try {
        java.util.Base64.getUrlDecoder().decode(padded)
    } catch (e: Exception) {
        return body
    }
    if (raw.size <= 48) return body
    val payload = raw.copyOfRange(16, raw.size)
    val seed = ByteArray(32) { i -> (f8V[i] xor f8K[i % f8K.size]).toByte() }
    val block = ByteArray(52)
    sha256(seed + ticket.toByteArray(Charsets.UTF_8)).copyInto(block, 0, 0, 32)
    raw.copyInto(block, 32, 0, 16)
    val out = ByteArray(payload.size)
    var counter = 0
    var pos = 0
    while (pos < payload.size) {
        block[48] = (counter shr 24).toByte()
        block[49] = (counter shr 16).toByte()
        block[50] = (counter shr 8).toByte()
        block[51] = counter.toByte()
        val stream = sha256(block.copyOf())
        val n = minOf(32, payload.size - pos)
        for (i in 0 until n) {
            out[pos + i] = (payload[pos + i].toInt() xor stream[i].toInt()).toByte()
        }
        pos += n
        counter++
    }
    return out.toString(Charsets.UTF_8)
}

private data class F8Candidate(
    val slug: String,
    val title: String,
    val isTv: Boolean,
    val year: Int?,
    val score: Int,
)
private data class F8Stream(
    val label: String,
    val url: String,
    val type: ExtractorLinkType,
    val res: String,
    val quality: Int,
    val base: String,
)
private data class F8Subtitle(val lang: String?, val url: String)
private data class F8Result(val streams: List<F8Stream>, val subtitles: List<F8Subtitle>)

private const val F8_DEFAULT_SERVER = "Tarazed"

/** Memo de 60 s por (slug, temporada, episodio); guarda streams + subs juntos. */
private val f8Cache = object {
    private val ttlMs = 60_000L
    private val data = HashMap<String, Pair<Long, F8Result>>()
    private val lock = Mutex()

    suspend fun get(key: String): F8Result? = lock.withLock {
        val hit = data[key] ?: return@withLock null
        if (System.currentTimeMillis() - hit.first > ttlMs) {
            data.remove(key)
            null
        } else {
            hit.second
        }
    }

    suspend fun set(key: String, value: F8Result) = lock.withLock {
        if (data.size >= 64) data.clear()
        data[key] = System.currentTimeMillis() to value
    }
}

private val f8Mutex = Mutex()

/**
 * GET directo de F8 sin `cfGet`/CloudflareKiller/WebView (retirado en v512).
 * Un 403/503 de Cloudflare se registra como `bloqueado_cf` y se sale con
 * timeout corto; el provider ya no está en el registro. Ver backlog
 * `docs/MEJORAS_PENDIENTES.md` (F8/BingeBang + Cloudflare).
 */
private suspend fun CineStreamExtractors.f8Get(
    url: String,
    headers: Map<String, String> = emptyMap(),
    accept: String = "application/json, text/plain, */*",
    referer: String? = null,
): String? {
    val h = mutableMapOf(
        "Accept" to accept,
        "User-Agent" to F8_UA,
    )
    if (referer != null) h["Referer"] = referer
    h.putAll(headers)
    return try {
        val res = app.get(
            url,
            headers = h,
            allowRedirects = true,
            timeout = F8_HTTP_TIMEOUT_SECONDS,
        )
        if (res.code == 200) {
            res.text
        } else {
            res.body.close()
            val cf = if (res.code == 403 || res.code == 503) " (bloqueado_cf)" else ""
            appLog(F8_TAG, "HTTP ${res.code} en ${redactUrl(url)}$cf")
            null
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        appLog(F8_TAG, "GET falló ${redactUrl(url)}: ${e.javaClass.simpleName}")
        null
    }
}

private suspend fun CineStreamExtractors.f8SearchOnce(
    query: String,
    wantTv: Boolean,
): List<F8Candidate>? {
    for (base in f8Bases) {
        val body = f8Get("$base/api/search/multi?query=${quote(query)}", referer = "$base/") ?: continue
        val results = try {
            JSONObject(body).optJSONArray("results")
        } catch (e: Exception) {
            appLog(F8_TAG, "search sin JSON en $base: ${e.message}")
            continue
        } ?: continue
        appLog(F8_TAG, "search ok $base results=${results.length()}")
        val cands = mutableListOf<F8Candidate>()
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            val playUrl = r.optString("play_url")
            if (playUrl.isBlank()) continue
            val slug = safeSlug(playUrl.trimEnd('/').substringAfterLast('/')) ?: continue
            val media = r.optString("media_type").ifBlank { "tv" }
            val isTv = media != "movie"
            if (isTv != wantTv) continue
            val title = r.optString("title").ifBlank { r.optString("name") }
                .ifBlank { slug.replace("-", " ") }
            val y = r.optString("year").trim().toIntOrNull()?.takeIf { it > 0 }
            cands.add(F8Candidate(slug, title, isTv, y, 0))
        }
        if (cands.isNotEmpty()) return cands
    }
    return null
}

private suspend fun CineStreamExtractors.f8Search(
    title: String?,
    originalTitle: String?,
    wantTv: Boolean,
    year: Int?,
): F8Candidate? {
    val aliases = listOf(title, originalTitle)
    val queries = listOfNotNull(title, originalTitle)
        .map { it.trim() }
        .filter { normKey(it).isNotEmpty() }
        .distinctBy { normKey(it) }
    for (q in queries) {
        val cands = f8SearchOnce(q, wantTv) ?: continue
        val ranked = cands
            .map { c -> c.copy(score = matchScore(c.title, null, aliases, year, c.year)) }
            .filter { it.score >= STREAMLAB_MATCH_THRESHOLD }
            .sortedWith(
                compareByDescending<F8Candidate> { it.score }
                    .thenBy { c ->
                        if (year == null || c.year == null) Int.MAX_VALUE
                        else kotlin.math.abs(c.year - year)
                    }
            )
        ranked.firstOrNull()?.let {
            appLog(F8_TAG, "match slug=${it.slug} score=${it.score} year=${it.year}")
            return it
        }
    }
    appLog(F8_TAG, "sin candidato fiable (wantTv=$wantTv year=$year)")
    return null
}

private fun f8Res(quality: String?): Pair<String, Int> {
    val q = quality.orEmpty()
    return when {
        q.contains("4K", ignoreCase = true) -> "2160p" to Qualities.P2160.value
        q.contains("FULL", ignoreCase = true) -> "1080p" to Qualities.P1080.value
        q.trim().equals("HD", ignoreCase = true) -> "720p" to Qualities.P720.value
        else -> {
            val n = getIndexQuality(q)
            if (n == Qualities.Unknown.value) (q.ifBlank { "Auto" }) to Qualities.Unknown.value
            else "${n}p" to n
        }
    }
}

private suspend fun CineStreamExtractors.f8Collect(
    slug: String,
    season: Int?,
    ep: Int,
): F8Result {
    val cacheKey = "$slug|${season ?: "movie"}|$ep"
    f8Cache.get(cacheKey)?.let { return it }
    return f8Mutex.withLock {
        f8Cache.get(cacheKey)?.let { return@withLock it }
        val streams = mutableListOf<F8Stream>()
        val subtitles = linkedMapOf<String, F8Subtitle>()
        for (base in f8Bases) {
            val playUrl = if (season == null) "$base/movie/play/$slug"
            else "$base/tv/play/$slug/${season}/$ep"
            val html = f8Get(playUrl, accept = "text/html", referer = "$base/") ?: continue
            val cfg = f8DecryptXor(html)
            if (cfg == null) {
                appLog(F8_TAG, "play sin config XOR en $base")
                continue
            }
            val ticket = f8TicketRegex.find(cfg)?.groupValues?.get(1)
            if (ticket.isNullOrBlank()) {
                appLog(F8_TAG, "play sin ticket en $base")
                continue
            }
            appLog(F8_TAG, "play ok $base (ticket ${ticket.length} chars)")
            val ph = mapOf(
                "Referer" to playUrl,
                "Origin" to base,
                "X-BB-Player" to "1",
                "X-BB-Ticket" to ticket,
            )
            val sourcesBody = f8Get("$base/api/player/sources", ph, referer = playUrl) ?: continue
            val payload = try {
                JSONObject(f8DecryptPayload(sourcesBody, ticket))
            } catch (e: Exception) {
                appLog(F8_TAG, "sources JSON inválido en $base: ${e.message}")
                continue
            }
            val servers = payload.optJSONArray("servers") ?: continue
            appLog(F8_TAG, "sources ok $base servers=${servers.length()}")
            for (i in 0 until servers.length()) {
                val sv = servers.optJSONObject(i) ?: continue
                val src = sv.optString("source_url")
                if (src.isBlank()) continue
                // Un server caído no tumba el inventario: se salta (rotación).
                val rbody = f8Get("$base/api/player/resolve?src=${quote(src)}", ph, referer = playUrl) ?: continue
                val resolved = try {
                    JSONObject(f8DecryptPayload(rbody, ticket))
                } catch (e: Exception) {
                    continue
                }
                val url = resolved.optString("url").takeIf { it.startsWith("http") } ?: continue
                val label = sv.optString("label").ifBlank { "srv" }
                val (res, q) = f8Res(sv.optString("quality").ifBlank { resolved.optString("quality") })
                val dup = label.equals("wezen", ignoreCase = true)
                val name = if (dup) "$label (dup F3)" else label
                val type = if (url.substringBefore('?').endsWith(".mp4", ignoreCase = true)) {
                    ExtractorLinkType.VIDEO
                } else {
                    ExtractorLinkType.M3U8
                }
                resolved.optJSONArray("subtitles")?.let { subs ->
                    for (j in 0 until subs.length()) {
                        val s = subs.optJSONObject(j) ?: continue
                        val subUrl = s.optString("url").ifBlank { s.optString("src") }
                        if (subUrl.isBlank()) continue
                        val lang = s.optString("lang").ifBlank { s.optString("label") }
                        subtitles.putIfAbsent(subUrl, F8Subtitle(lang.takeIf { it.isNotBlank() }, subUrl))
                    }
                }
                streams.add(F8Stream(name, url, type, res, q, base))
            }
            if (streams.isNotEmpty()) break
        }
        // El server por defecto va primero si está; nunca se sustituye por otro.
        val default = streams.firstOrNull { it.label.equals(F8_DEFAULT_SERVER, ignoreCase = true) }
        val ordered = if (default != null) listOf(default) + streams.filter { it !== default } else streams
        val result = F8Result(ordered, subtitles.values.toList())
        f8Cache.set(cacheKey, result)
        appLog(F8_TAG, "play $slug s=${season ?: 1} e=$ep -> ${ordered.map { it.label }} subs=${result.subtitles.size}")
        result
    }
}

/**
 * F8 (DORMIDO, fuera del registro desde v512): búsqueda por título → play →
 * config XOR (ticket) → `/api/player/sources` → `/api/player/resolve` por
 * server. Cifrado ChaCha-like con SHA-256 (port de waelum.js vía `f8.py`).
 * BingeBang responde challenge Cloudflare; la WebView de `cfGet` bloqueaba
 * el Loading 60 s en tablet. Se conserva con HTTP directo y timeout corto
 * (8 s/15 s) hasta decidir en otra sesión si es viable o se elimina.
 */
// ── F2 · novahd.cc (MovieBox HLS HEVC) ──────────────────────────────
private const val F2_TAG = "StreamlabF2"
private const val F2_BASE = "https://novahd.cc"
// Un visitor por sesión (la API lo usa como id de cliente).
private val f2Visitor: String by lazy { java.util.UUID.randomUUID().toString() }

private data class F2Stream(
    val provider: String,
    val url: String,
    val type: String,
    val quality: String,
)

/** Memo de 60 s por (tmdb, temporada, episodio). */
private val f2Cache = object {
    private val ttlMs = 60_000L
    private val data = HashMap<String, Pair<Long, List<F2Stream>>>()
    private val lock = Mutex()

    suspend fun get(key: String): List<F2Stream>? = lock.withLock {
        val hit = data[key] ?: return@withLock null
        if (System.currentTimeMillis() - hit.first > ttlMs) {
            data.remove(key)
            null
        } else {
            hit.second
        }
    }

    suspend fun set(key: String, value: List<F2Stream>) = lock.withLock {
        if (data.size >= 64) data.clear()
        data[key] = System.currentTimeMillis() to value
    }
}

private val f2Mutex = Mutex()

private suspend fun f2Collect(tmdb: Int, season: Int?, ep: Int): List<F2Stream> {
    val key = "$tmdb|${season ?: "movie"}|$ep"
    f2Cache.get(key)?.let { return it }
    return f2Mutex.withLock {
        f2Cache.get(key)?.let { return@withLock it }
        val headers = mapOf(
            "x-nova-visitor" to f2Visitor,
            "Accept" to "application/json, text/plain, */*",
            "Referer" to "$F2_BASE/",
        )
        val found = mutableListOf<F2Stream>()
        try {
            // /api/config declara flags/seguridad; su fallo no es fatal.
            try {
                app.get("$F2_BASE/api/config", headers = headers, timeout = HTTP_TIMEOUT_BRIEF_SECONDS)
            } catch (e: Exception) {
                Log.d(F2_TAG, "config falló (no fatal): ${e.message}")
            }
            val path = if (season == null) "/api/sources?type=movie&tmdbId=$tmdb"
            else "/api/sources?type=show&tmdbId=$tmdb&season=$season&episode=$ep"
            val response = app.get(F2_BASE + path, headers = headers, timeout = HTTP_TIMEOUT_STANDARD_SECONDS)
            if (response.code == 200) {
                val data = JSONObject(response.text)
                var sources = data.optJSONArray("sources")
                if (sources == null) {
                    sources = data.optJSONObject("data")?.optJSONArray("sources")
                }
                if (sources != null) {
                    for (i in 0 until sources.length()) {
                        val s = sources.optJSONObject(i) ?: continue
                        val url = s.optString("url").takeIf { it.startsWith("http") } ?: continue
                        found.add(
                            F2Stream(
                                provider = s.optString("provider")
                                    .ifBlank { s.optString("server").ifBlank { "s$i" } },
                                url = url,
                                type = s.optString("type").ifBlank { "hls" },
                                quality = s.optString("quality"),
                            )
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(F2_TAG, "sources falló: ${e.message}")
        }
        f2Cache.set(key, found)
        Log.d(F2_TAG, "tv/$tmdb/${season ?: 1}/$ep -> ${found.map { it.provider }}")
        found
    }
}

/**
 * F2: `/api/config` + `/api/sources?type=show|movie&tmdbId=`. La `url` es el
 * máster HLS efímero (leer siempre de la respuesta, nunca hardcodear hosts
 * `*.workers.dev`). HEVC: se etiqueta, no todos los móviles lo decodifican.
 */
suspend fun CineStreamExtractors.invokeF2(
    tmdbId: Int?,
    season: Int? = null,
    episode: Int? = null,
    callback: (ExtractorLink) -> Unit,
) {
    if (tmdbId == null) return
    withTimeout(45_000L) {
        val ep = (episode ?: 1).coerceAtLeast(1)
        f2Collect(tmdbId, season, ep).forEach { s ->
            val q = s.quality.ifBlank { "1080p" }
            val label = "F2 - NovaHD - ${s.provider} - $q HEVC"
            val type = when (s.type.lowercase(Locale.ROOT)) {
                "mp4" -> ExtractorLinkType.VIDEO
                "hls", "m3u8" -> ExtractorLinkType.M3U8
                else -> INFER_TYPE
            }
            callback.invoke(newExtractorLink(label, label, s.url, type) {
                headers = mapOf("Referer" to "$F2_BASE/")
                quality = getIndexQuality(s.quality)
            })
        }
    }
}

suspend fun CineStreamExtractors.invokeF8(
    title: String?,
    originalTitle: String? = null,
    year: Int? = null,
    airedYear: Int? = null,
    season: Int? = null,
    episode: Int? = null,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit,
) {
    if (title.isNullOrBlank() && originalTitle.isNullOrBlank()) return
    withTimeout(F8_PIPELINE_TIMEOUT_MS) {
        val wantTv = season != null
        val refYear = airedYear ?: year
        val cand = f8Search(title, originalTitle, wantTv, refYear) ?: return@withTimeout
        val ep = (episode ?: 1).coerceAtLeast(1)
        val result = f8Collect(cand.slug, season, ep)
        // Los subtítulos se emiten SIEMPRE desde el resultado (también en cache hit).
        result.subtitles.forEach { sub ->
            mySubtitleCallback(sub.lang, sub.url, subtitleCallback, "F8")
        }
        result.streams.forEach { s ->
            val label = "F8 - BingeBang - ${s.label} - ${s.res}"
            appLog(F8_TAG, "emit ${s.label} ${s.res} url=${redactUrl(s.url)}")
            callback.invoke(newExtractorLink(label, label, s.url, s.type) {
                headers = mapOf("Referer" to "${s.base}/", "User-Agent" to F8_UA)
                quality = s.quality
            })
        }
    }
}
