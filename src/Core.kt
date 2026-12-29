package com.reelgrab

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.zip.GZIPInputStream

const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

private val linkRegex = Regex("""(?:instagram\.com|instagr\.am)/(?:[\w.]+/)?(?:reels?|p|tv)/([\w-]+)""")

fun shortcode(text: CharSequence?): String? {
    if (text.isNullOrBlank()) return null
    return linkRegex.find(text)?.groupValues?.getOrNull(1)
}

fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

fun connect(url: String, agent: String = UA, connectMs: Int = 7000, readMs: Int = 12000): HttpURLConnection =
    (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = connectMs
        readTimeout = readMs
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", agent)
        setRequestProperty("Accept-Encoding", "gzip")
    }

private fun readBody(conn: HttpURLConnection): String {
    val stream = if ("gzip".equals(conn.contentEncoding, ignoreCase = true)) {
        GZIPInputStream(conn.inputStream)
    } else {
        conn.inputStream
    }
    return stream.bufferedReader().use { it.readText() }
}

/**
 * Fast multi-stage logged-out HTTP extraction (no WebView overhead).
 * Stage 1: Direct post page JSON script scan.
 * Stage 2: Lightweight /embed/captioned/ endpoint fallback.
 */
fun fromPage(code: String): JSONObject? {
    // Stage 1: Direct public page
    fetchDirectPage(code)?.let { return it }
    // Stage 2: Lightweight embed page (fast fallback for many reels/posts)
    fetchEmbedPage(code)?.let { return it }
    return null
}

private fun fetchDirectPage(code: String): JSONObject? {
    var conn: HttpURLConnection? = null
    return try {
        conn = connect(
            "https://www.instagram.com/p/$code/",
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
            connectMs = 6000,
            readMs = 10000
        )
        conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        conn.setRequestProperty("Referer", "https://www.instagram.com/")
        conn.setRequestProperty("x-ig-app-id", "936619743392459")
        if (conn.responseCode !in 200..299) return null
        val html = readBody(conn)
        Regex("""<script type="application/json"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(html)
            .map { it.groupValues[1] }
            .filter { "xig_polaris_media" in it || "xdt_shortcode_media" in it }
            .mapNotNull { raw -> try { findMediaNode(JSONObject(raw)) } catch (_: Exception) { null } }
            .firstOrNull()
    } catch (_: Exception) {
        null
    } finally {
        conn?.disconnect()
    }
}

private fun fetchEmbedPage(code: String): JSONObject? {
    var conn: HttpURLConnection? = null
    return try {
        conn = connect("https://www.instagram.com/p/$code/embed/captioned/", UA, connectMs = 5000, readMs = 8000)
        conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        if (conn.responseCode !in 200..299) return null
        val html = readBody(conn)

        // Try gql_data embedded inside TimeSliceImpl
        val gqlMatch = Regex("""\\"gql_data\\":(\{.*?\}),\\"has_public_story\\"""").find(html)
        if (gqlMatch != null) {
            val unescaped = gqlMatch.groupValues[1]
                .replace("""\"""", "\"")
                .replace("""\/""", "/")
                .replace("""\\u0026""", "&")
            try {
                val gql = JSONObject(unescaped)
                gql.optJSONObject("shortcode_media")?.let { return it }
            } catch (_: Exception) {}
        }

        // Try direct video_url inside embed HTML
        val videoUrl = Regex(""""video_url"\s*:\s*"(https:[^"]+)"""").find(html)?.groupValues?.get(1)
            ?.replace("""\/""", "/")
            ?.replace("""\u0026""", "&")
        val imgUrl = Regex("""class="EmbeddedMediaImage"[^>]*src="(https://[^"]+)"""").find(html)?.groupValues?.get(1)
            ?.replace("&amp;", "&")
        val user = Regex("""class="UsernameText"[^>]*>([^<]+)<""").find(html)?.groupValues?.get(1)?.trim() ?: "instagram"
        val caption = Regex("""class="Caption"[^>]*>(.*?)</div>""", RegexOption.DOT_MATCHES_ALL).find(html)
            ?.groupValues?.get(1)?.replace(Regex("<[^>]+>"), " ")?.replace(Regex("\\s+"), " ")?.trim().orEmpty()

        if (videoUrl != null || imgUrl != null) {
            JSONObject().apply {
                put("user", JSONObject().put("username", user))
                put("caption", JSONObject().put("text", caption))
                put("partial", videoUrl == null)
                if (imgUrl != null) {
                    put("image_versions2", JSONObject().put("candidates", JSONArray().put(JSONObject().put("url", imgUrl))))
                }
                if (videoUrl != null) {
                    put("video_versions", JSONArray().put(JSONObject().put("width", 1080).put("height", 1920).put("url", videoUrl)))
                }
            }
        } else null
    } catch (_: Exception) {
        null
    } finally {
        conn?.disconnect()
    }
}

private fun findMediaNode(node: Any?): JSONObject? = when (node) {
    is JSONObject -> node.optJSONObject("xig_polaris_media")?.optJSONObject("if_not_gated_logged_out")
        ?: node.optJSONObject("xdt_shortcode_media")
        ?: node.keys().asSequence().firstNotNullOfOrNull { findMediaNode(node.opt(it)) }
    is JSONArray -> (0 until node.length()).firstNotNullOfOrNull { findMediaNode(node.opt(it)) }
    else -> null
}

/** A single downloadable slide/media element (video or photo). */
class MediaSlide(val videos: List<Pair<String, String>>, val cover: String) {
    val isVideo: Boolean get() = videos.isNotEmpty()
    val bestLabel: String get() = videos.firstOrNull()?.first ?: "Photo"
}

/** Parses both Polaris JSON and GraphQL shortcode_media JSON, with full carousel support. */
class Post(item: JSONObject) {
    val user: String = (
        item.optJSONObject("user")?.optString("username")
            ?: item.optJSONObject("owner")?.optString("username")
        )?.takeIf { it.matches(Regex("[\\w.]+")) } ?: "instagram"

    private val coverOnly = item.optBoolean("partial")

    val caption: String = (
        item.optJSONObject("caption")?.optString("text")
            ?: item.optJSONObject("edge_media_to_caption")?.optJSONArray("edges")
                ?.optJSONObject(0)?.optJSONObject("node")?.optString("text")
        ).orEmpty().trim()

    val slides: List<MediaSlide> = run {
        val carousel = item.optJSONArray("carousel_media").objects()
        val sidecar = item.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges")
            .objects().mapNotNull { it.optJSONObject("node") }
        val rawNodes = when {
            carousel.isNotEmpty() -> carousel
            sidecar.isNotEmpty() -> sidecar
            else -> listOf(item)
        }
        rawNodes.map { parseSlide(it) }.filter { it.videos.isNotEmpty() || it.cover.isNotEmpty() }
    }

    val isCarousel: Boolean get() = slides.size > 1
    private val primary: MediaSlide? get() = slides.firstOrNull { it.isVideo } ?: slides.firstOrNull()
    val cover: String get() = primary?.cover.orEmpty()
    val videos: List<Pair<String, String>> get() = primary?.videos.orEmpty()

    val typeBadge: String get() = when {
        coverOnly -> "COVER ONLY"
        isCarousel -> "CAROUSEL · ${slides.size}"
        videos.isNotEmpty() -> "REEL · ${videos.first().first}"
        cover.isNotEmpty() -> "PHOTO"
        else -> "POST"
    }

    private fun parseSlide(node: JSONObject): MediaSlide {
        val coverUrl = (
            node.optJSONObject("image_versions2")?.optJSONArray("candidates").objects()
                .firstOrNull()?.optString("url")
                ?: node.optString("display_url")
                ?: node.optString("thumbnail_src")
            ).takeIf { it.startsWith("https://") }.orEmpty()

        val parsedVideos = node.optJSONArray("video_versions").objects()
            .map { minOf(it.optInt("width"), it.optInt("height")) to it.optString("url") }
            .filter { it.second.startsWith("https://") }
            .sortedByDescending { it.first }
            .distinctBy { it.first }
            .map { (if (it.first > 0) "${it.first}p" else "Original") to it.second }
            .toMutableList()

        if (parsedVideos.isEmpty()) {
            val single = node.optString("video_url")
            if (single.startsWith("https://")) {
                val dim = node.optJSONObject("dimensions")
                val w = dim?.optInt("width") ?: 0
                val h = dim?.optInt("height") ?: 0
                val q = minOf(w, h)
                parsedVideos.add((if (q > 0) "${q}p" else "HD") to single)
            }
        }
        return MediaSlide(parsedVideos, coverUrl)
    }
}

/** Small persistent lists: link history and saved audio. */
object Library {
    private fun prefs(c: Context) = c.getSharedPreferences("library", Context.MODE_PRIVATE)

    fun read(c: Context, key: String): List<JSONObject> =
        try { JSONArray(prefs(c).getString(key, "[]")).objects() } catch (_: JSONException) { emptyList() }

    private fun write(c: Context, key: String, list: List<JSONObject>) {
        prefs(c).edit().putString(key, JSONArray(list).toString()).apply()
    }

    fun add(c: Context, key: String, entry: JSONObject) =
        write(c, key, (listOf(entry) + read(c, key).filter { it.optString("id") != entry.optString("id") }).take(100))

    fun remove(c: Context, key: String, id: String) =
        write(c, key, read(c, key).filter { it.optString("id") != id })

    fun clear(c: Context, key: String) = write(c, key, emptyList())
}

/** Downloads the video and remuxes its audio track losslessly to Download/ReelGrab without re-encoding. */
fun saveAudio(c: Context, url: String, name: String, cancel: java.util.concurrent.atomic.AtomicBoolean, progress: (Int) -> Unit) {
    val stamp = System.currentTimeMillis()
    val video = File(c.cacheDir, "tmp_$stamp.mp4")
    val audio = File(c.cacheDir, "tmp_$stamp.m4a")
    var http: HttpURLConnection? = null
    try {
        http = connect(url, UA, connectMs = 10000, readMs = 25000)
        http.setRequestProperty("Accept-Encoding", "identity")
        val total = http.contentLengthLong
        http.inputStream.use { input ->
            BufferedOutputStream(video.outputStream(), 65536).use { out ->
                val bytes = ByteArray(65536)
                var done = 0L
                var last = 0
                while (true) {
                    if (cancel.get()) throw InterruptedException("Cancelled")
                    val n = input.read(bytes)
                    if (n < 0) break
                    out.write(bytes, 0, n)
                    done += n
                    val p = if (total > 0) ((done * 90) / total).toInt().coerceIn(0, 90) else 0
                    if (p > last) {
                        last = p
                        progress(p)
                    }
                }
            }
        }
        if (cancel.get()) throw InterruptedException("Cancelled")
        progress(92)
        val source = MediaExtractor()
        try {
            source.setDataSource(video.path)
            val track = (0 until source.trackCount).firstOrNull {
                source.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException("No audio track found in video")
            source.selectTrack(track)
            val muxer = MediaMuxer(audio.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val target = muxer.addTrack(source.getTrackFormat(track))
                muxer.start()
                val buffer = ByteBuffer.allocate(1 shl 20)
                val info = MediaCodec.BufferInfo()
                while (true) {
                    val n = source.readSampleData(buffer, 0)
                    if (n < 0) break
                    val flags = if ((source.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else 0
                    info.set(0, n, source.sampleTime, flags)
                    muxer.writeSampleData(target, buffer, info)
                    source.advance()
                }
                muxer.stop()
            } finally {
                muxer.release()
            }
        } finally {
            source.release()
        }
        progress(97)
        val values = ContentValues().apply {
            put("_display_name", name)
            put("mime_type", "audio/mp4")
            put("relative_path", "Download/ReelGrab")
        }
        val uri = c.contentResolver.insert(Uri.parse("content://media/external_primary/downloads"), values)
            ?: throw IOException("Could not create MediaStore entry")
        c.contentResolver.openOutputStream(uri)?.use { out ->
            audio.inputStream().use { it.copyTo(out, 65536) }
        } ?: throw IOException("Could not write audio file")
        progress(100)
        Library.add(
            c,
            "audio",
            JSONObject()
                .put("id", uri.toString())
                .put("name", name)
                .put("size", audio.length())
                .put("time", System.currentTimeMillis())
        )
    } finally {
        http?.disconnect()
        video.delete()
        audio.delete()
    }
}
