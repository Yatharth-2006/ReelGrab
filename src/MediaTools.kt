package com.reelgrab

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Build
import android.provider.OpenableColumns
import android.graphics.SurfaceTexture
import android.view.Surface
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class QualityPreset(
    val title: String,
    val shortLabel: String,
    val maxShortSide: Int,
    val bpp: Float,
    val maxFps: Int,
    val subtitle: String
) {
    ORIGINAL(
        "Original (Best quality)",
        "Original · Best",
        0,
        0f,
        0,
        "Zero re-encoding · fastest & highest quality"
    ),
    HIGH_1080P(
        "High · 1080p",
        "High 1080p",
        1080,
        0.135f,
        60,
        "Visually crisp · smart bitrate savings"
    ),
    BALANCED_720P(
        "Balanced · 720p",
        "Balanced 720p",
        720,
        0.095f,
        30,
        "Great clarity · 55–75% smaller file"
    ),
    COMPACT_480P(
        "Compact · 480p",
        "Compact 480p",
        480,
        0.072f,
        30,
        "Ultra-small · fast sharing on mobile data"
    ),
    TARGET_MB(
        "Target Size (MB)",
        "Target MB",
        0,
        0.09f,
        30,
        "Fit under WhatsApp, Discord, or custom MB cap"
    )
}

data class CompressConfig(
    val preset: QualityPreset = QualityPreset.ORIGINAL,
    val targetMb: Float = 8.4f,
    val useHevc: Boolean = false,
    val keepAudio: Boolean = true,
    val trimStartMs: Long = 0L,
    val trimEndMs: Long = -1L
) {
    fun pillLabel(): String = when (preset) {
        QualityPreset.TARGET_MB -> "Target ≤${formatMbValue(targetMb)} MB"
        else -> preset.shortLabel
    }

    fun suffix(): String = when (preset) {
        QualityPreset.ORIGINAL -> ""
        QualityPreset.HIGH_1080P -> "_1080p"
        QualityPreset.BALANCED_720P -> "_720p"
        QualityPreset.COMPACT_480P -> "_480p"
        QualityPreset.TARGET_MB -> "_${formatMbValue(targetMb).replace('.', 'p')}MB"
    }
}

data class VideoInfo(
    val width: Int,
    val height: Int,
    val rotation: Int,
    val durationMs: Long,
    val sizeBytes: Long,
    val bitrateBps: Int,
    val fps: Int,
    val hasAudio: Boolean,
    val audioBitrateBps: Int,
    val displayName: String
) {
    val displayWidth: Int get() = if (rotation == 90 || rotation == 270) height else width
    val displayHeight: Int get() = if (rotation == 90 || rotation == 270) width else height
}

data class CompressResult(
    val uri: Uri,
    val displayName: String,
    val origBytes: Long,
    val outBytes: Long,
    val savedPct: Int
)

enum class SplitMode {
    BY_SIZE_MB,
    BY_DURATION_SEC,
    BY_PARTS,
    TRIM_RANGE
}

data class SplitConfig(
    val mode: SplitMode,
    val maxSizeMb: Float = 15f,
    val segmentDurationSec: Float = 30f,
    val partCount: Int = 2,
    val trimStartSec: Float = 0f,
    val trimEndSec: Float = 0f
)

data class SplitPart(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long
)

fun formatMbValue(mb: Float): String {
    val rounded = (mb * 10f).roundToInt() / 10f
    return if (rounded == rounded.toInt().toFloat()) rounded.toInt().toString() else String.format("%.1f", rounded)
}

fun formatDurationShort(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val min = totalSec / 60
    val sec = totalSec % 60
    return String.format("%d:%02d", min, sec)
}

/** Checks if the device has an H.265/HEVC encoder (preferring hardware). */
fun isHevcEncoderSupported(): Boolean {
    return try {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        list.codecInfos.any { info ->
            if (!info.isEncoder) return@any false
            val supportsHevc = info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }
            if (!supportsHevc) return@any false
            if (Build.VERSION.SDK_INT >= 29) !info.isSoftwareOnly else !info.name.startsWith("OMX.google.", true)
        }
    } catch (_: Exception) {
        false
    }
}

/** Probes resolution, rotation, duration, bitrate, FPS, audio, and size for a local video Uri. */
fun probeVideoInfo(context: Context, uri: Uri, fallbackName: String = "video.mp4"): VideoInfo {
    var displayName = fallbackName
    var sizeBytes = 0L
    try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (nIdx >= 0) c.getString(nIdx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                if (sIdx >= 0 && !c.isNull(sIdx)) sizeBytes = c.getLong(sIdx)
            }
        }
    } catch (_: Exception) {}

    if (sizeBytes <= 0L) {
        try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length > 0) sizeBytes = afd.length
            }
        } catch (_: Exception) {}
    }

    var width = 0
    var height = 0
    var rotation = 0
    var durationMs = 0L
    var bitrateBps = 0
    val mmr = MediaMetadataRetriever()
    try {
        mmr.setDataSource(context, uri)
        width = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
        height = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        rotation = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        bitrateBps = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0
    } catch (_: Exception) {
    } finally {
        try { mmr.release() } catch (_: Exception) {}
    }

    var fps = 30
    var hasAudio = false
    var audioBitrate = 128_000
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(context, uri, null)
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val m = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
            if (m.startsWith("video/")) {
                if (width <= 0 && fmt.containsKey(MediaFormat.KEY_WIDTH)) width = fmt.getInteger(MediaFormat.KEY_WIDTH)
                if (height <= 0 && fmt.containsKey(MediaFormat.KEY_HEIGHT)) height = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    val f = fmt.getInteger(MediaFormat.KEY_FRAME_RATE)
                    if (f in 10..120) fps = f
                }
                if (durationMs <= 0L && fmt.containsKey(MediaFormat.KEY_DURATION)) {
                    durationMs = fmt.getLong(MediaFormat.KEY_DURATION) / 1000L
                }
            } else if (m.startsWith("audio/")) {
                hasAudio = true
                if (fmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
                    val ab = fmt.getInteger(MediaFormat.KEY_BIT_RATE)
                    if (ab in 24_000..512_000) audioBitrate = ab
                }
            }
        }
    } catch (_: Exception) {
    } finally {
        try { extractor.release() } catch (_: Exception) {}
    }

    if (bitrateBps <= 0 && sizeBytes > 0L && durationMs > 0L) {
        bitrateBps = ((sizeBytes * 8_000L) / durationMs).toInt().coerceIn(250_000, 30_000_000)
    }

    return VideoInfo(
        width = width.coerceAtLeast(0),
        height = height.coerceAtLeast(0),
        rotation = rotation,
        durationMs = durationMs.coerceAtLeast(0L),
        sizeBytes = sizeBytes.coerceAtLeast(0L),
        bitrateBps = bitrateBps,
        fps = fps,
        hasAudio = hasAudio,
        audioBitrateBps = audioBitrate,
        displayName = displayName
    )
}

/** Saves a generated local file into Download/ReelGrab via MediaStore and registers it in Library. */
fun saveFileToMediaStore(
    context: Context,
    file: File,
    displayName: String,
    mimeType: String,
    libraryKey: String = "media"
): Uri {
    val values = ContentValues().apply {
        put("_display_name", displayName)
        put("mime_type", mimeType)
        put("relative_path", "Download/ReelGrab")
    }
    val uri = context.contentResolver.insert(Uri.parse("content://media/external_primary/downloads"), values)
        ?: throw IOException("Could not create Downloads/ReelGrab entry")
    context.contentResolver.openOutputStream(uri)?.use { out ->
        file.inputStream().use { it.copyTo(out, 65536) }
    } ?: throw IOException("Could not write output file")

    Library.add(
        context,
        libraryKey,
        JSONObject()
            .put("id", uri.toString())
            .put("name", displayName)
            .put("size", file.length())
            .put("time", System.currentTimeMillis())
    )
    return uri
}

/** Losslessly extracts the audio track from any local video Uri into Download/ReelGrab (.m4a). */
fun extractAudioFromUri(
    context: Context,
    sourceUri: Uri,
    outName: String,
    cancel: AtomicBoolean,
    onProgress: (Int) -> Unit
): Uri {
    val outFile = File(context.cacheDir, "rg_aud_${System.currentTimeMillis()}.m4a")
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(context, sourceUri, null)
        val audioTrack = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: throw IOException("This video has no audio track.")

        val format = extractor.getTrackFormat(audioTrack)
        val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
        extractor.selectTrack(audioTrack)

        val muxer = MediaMuxer(outFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val target = muxer.addTrack(format)
            muxer.start()
            val buf = ByteBuffer.allocate(1 shl 20)
            val info = MediaCodec.BufferInfo()
            var lastPct = 0
            while (true) {
                if (cancel.get()) throw InterruptedException("Cancelled")
                val n = extractor.readSampleData(buf, 0)
                if (n < 0) break
                val flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else 0
                val pts = extractor.sampleTime.coerceAtLeast(0L)
                info.set(0, n, pts, flags)
                muxer.writeSampleData(target, buf, info)
                if (durationUs > 0L) {
                    val p = ((pts * 94L) / durationUs).toInt().coerceIn(0, 94)
                    if (p > lastPct) {
                        lastPct = p
                        onProgress(p)
                    }
                }
                extractor.advance()
            }
            muxer.stop()
        } finally {
            try { muxer.release() } catch (_: Exception) {}
        }
        onProgress(97)
        val uri = saveFileToMediaStore(context, outFile, outName, "audio/mp4", libraryKey = "audio")
        onProgress(100)
        return uri
    } finally {
        try { extractor.release() } catch (_: Exception) {}
        outFile.delete()
    }
}

/** Downloads an Instagram video URL to cache and compresses it on-device using hardware MediaCodec. */
fun downloadAndCompress(
    context: Context,
    url: String,
    baseName: String,
    config: CompressConfig,
    cancel: AtomicBoolean,
    onProgress: (Int, String) -> Unit
): CompressResult {
    val stamp = System.currentTimeMillis()
    val tmpIn = File(context.cacheDir, "rg_dl_$stamp.mp4")
    var http: HttpURLConnection? = null
    try {
        onProgress(2, "Downloading")
        http = connect(url, UA, connectMs = 10000, readMs = 30000)
        http.setRequestProperty("Accept-Encoding", "identity")
        val total = http.contentLengthLong
        http.inputStream.use { input ->
            BufferedOutputStream(tmpIn.outputStream(), 65536).use { out ->
                val buf = ByteArray(65536)
                var done = 0L
                var last = 0
                while (true) {
                    if (cancel.get()) throw InterruptedException("Cancelled")
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    val p = if (total > 0L) ((done * 36L) / total).toInt().coerceIn(2, 36) else 15
                    if (p > last) {
                        last = p
                        onProgress(p, "Downloading")
                    }
                }
            }
        }
        val outName = "${baseName.substringBeforeLast('.')}${config.suffix()}.mp4"
        return VideoCompressor.compressFile(
            context = context,
            sourceFile = tmpIn,
            outDisplayName = outName,
            config = config,
            cancel = cancel
        ) { pct ->
            val mapped = 36 + ((pct * 64) / 100)
            onProgress(mapped.coerceIn(36, 100), "Compressing")
        }
    } finally {
        http?.disconnect()
        tmpIn.delete()
    }
}

/**
 * Hardware-accelerated GPU video compressor (MediaExtractor -> MediaCodec Decoder ->
 * EGL14 OpenGL ES 2.0 SurfaceTexture -> MediaCodec Encoder -> MediaMuxer)
 * with bit-exact lossless audio stream copy.
 */
object VideoCompressor {
    private const val TIMEOUT_US = 10_000L

    fun compressUri(
        context: Context,
        sourceUri: Uri,
        outDisplayName: String,
        config: CompressConfig,
        cancel: AtomicBoolean,
        onProgress: (Int) -> Unit
    ): CompressResult {
        // Copy content Uri to a fast local temp file if needed so dual extractors + sizing are 100% reliable across OEMs.
        val tmpIn = File(context.cacheDir, "rg_src_${System.currentTimeMillis()}.mp4")
        return try {
            onProgress(2)
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                BufferedOutputStream(tmpIn.outputStream(), 65536).use { out ->
                    val buf = ByteArray(65536)
                    while (true) {
                        if (cancel.get()) throw InterruptedException("Cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
            } ?: throw IOException("Could not read selected video.")
            compressFile(context, tmpIn, outDisplayName, config, cancel) { pct ->
                onProgress((4 + (pct * 96) / 100).coerceIn(4, 100))
            }
        } finally {
            tmpIn.delete()
        }
    }

    fun compressFile(
        context: Context,
        sourceFile: File,
        outDisplayName: String,
        config: CompressConfig,
        cancel: AtomicBoolean,
        onProgress: (Int) -> Unit
    ): CompressResult {
        val origBytes = sourceFile.length()
        if (origBytes <= 0L) throw IOException("Source video file is empty.")

        val outFile = File(context.cacheDir, "rg_cmp_${System.currentTimeMillis()}.mp4")
        val mmr = MediaMetadataRetriever()
        var rotation = 0
        var metaDurationMs = 0L
        try {
            mmr.setDataSource(sourceFile.path)
            rotation = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            metaDurationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }

        val videoExtractor = MediaExtractor()
        var audioExtractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var inputSurface: InputSurface? = null
        var outputSurface: OutputSurface? = null
        var muxer: MediaMuxer? = null

        try {
            videoExtractor.setDataSource(sourceFile.path)
            val vTrack = (0 until videoExtractor.trackCount).firstOrNull {
                videoExtractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw IOException("No video track found.")

            val inVideoFormat = videoExtractor.getTrackFormat(vTrack)
            val inMime = inVideoFormat.getString(MediaFormat.KEY_MIME) ?: MediaFormat.MIMETYPE_VIDEO_AVC
            val inWidth = inVideoFormat.getInteger(MediaFormat.KEY_WIDTH)
            val inHeight = inVideoFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val inFps = if (inVideoFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                inVideoFormat.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(15, 60)
            } else 30
            val totalDurationUs = when {
                inVideoFormat.containsKey(MediaFormat.KEY_DURATION) -> inVideoFormat.getLong(MediaFormat.KEY_DURATION)
                metaDurationMs > 0L -> metaDurationMs * 1000L
                else -> 1_000_000L
            }

            val trimStartUs = (config.trimStartMs * 1000L).coerceIn(0L, totalDurationUs)
            val trimEndUs = if (config.trimEndMs > 0L) {
                (config.trimEndMs * 1000L).coerceIn(trimStartUs + 100_000L, totalDurationUs)
            } else totalDurationUs
            val activeDurationUs = (trimEndUs - trimStartUs).coerceAtLeast(200_000L)
            val activeDurationSec = activeDurationUs / 1_000_000.0

            // Probe audio track if keeping audio
            var aTrack = -1
            var inAudioFormat: MediaFormat? = null
            var audioBitrateBps = 0
            if (config.keepAudio) {
                audioExtractor = MediaExtractor().apply { setDataSource(sourceFile.path) }
                aTrack = (0 until audioExtractor.trackCount).firstOrNull {
                    audioExtractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: -1
                if (aTrack >= 0) {
                    inAudioFormat = audioExtractor.getTrackFormat(aTrack)
                    audioBitrateBps = if (inAudioFormat.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        inAudioFormat.getInteger(MediaFormat.KEY_BIT_RATE).coerceIn(32_000, 320_000)
                    } else 128_000
                }
            }

            // Compute target resolution, FPS, codec, and bitrate
            val useHevc = config.useHevc && isHevcEncoderSupported()
            val outMime = if (useHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val targetFps = if (config.preset.maxFps in 1..inFps) config.preset.maxFps else inFps

            var maxShort = config.preset.maxShortSide
            val origShort = min(inWidth, inHeight)

            fun scaledDims(shortCap: Int): Pair<Int, Int> {
                val scale = if (shortCap in 1 until origShort) shortCap.toDouble() / origShort.toDouble() else 1.0
                val rawW = (inWidth * scale).roundToInt()
                val rawH = (inHeight * scale).roundToInt()
                // Round to multiples of 16 for universal hardware encoder stride safety
                val w = max(160, ((rawW + 8) / 16) * 16)
                val h = max(160, ((rawH + 8) / 16) * 16)
                return w to h
            }

            var (outW, outH) = scaledDims(maxShort)
            val origTotalBitrate = ((origBytes * 8.0) / max(0.5, totalDurationUs / 1_000_000.0)).toInt()

            val targetVideoBitrate: Int = if (config.preset == QualityPreset.TARGET_MB) {
                // Decimal MB (1,000,000) with 10% container + VBR overshoot safety margin
                val budgetBytes = config.targetMb.coerceAtLeast(0.5f) * 1_000_000.0 * 0.90
                val totalTargetBps = (budgetBytes * 8.0) / activeDurationSec
                if (totalTargetBps - audioBitrateBps < 180_000) {
                    val minMb = kotlin.math.ceil((180_000 + audioBitrateBps) * activeDurationSec / 7_200_000.0)
                    throw IOException("Target too small for this length. Use at least ${formatMbValue(minMb.toFloat())} MB or turn off audio.")
                }
                val videoBps = (totalTargetBps - audioBitrateBps).toInt().coerceAtLeast(180_000)
                // Auto-downscale if implied BPP is too low for crisp visual quality
                var bpp = videoBps.toDouble() / (outW.toDouble() * outH.toDouble() * targetFps.toDouble())
                val minBpp = if (useHevc) 0.032 else 0.045
                if (bpp < minBpp && origShort > 720) {
                    val d = scaledDims(720); outW = d.first; outH = d.second
                    bpp = videoBps.toDouble() / (outW.toDouble() * outH.toDouble() * targetFps.toDouble())
                }
                if (bpp < minBpp && origShort > 480) {
                    val d = scaledDims(480); outW = d.first; outH = d.second
                    bpp = videoBps.toDouble() / (outW.toDouble() * outH.toDouble() * targetFps.toDouble())
                }
                if (bpp < minBpp && origShort > 360) {
                    val d = scaledDims(360); outW = d.first; outH = d.second
                }
                videoBps.coerceAtMost(max(origTotalBitrate, 500_000))
            } else {
                val hevcFactor = if (useHevc) 0.72 else 1.0
                val ideal = (outW.toDouble() * outH.toDouble() * targetFps.toDouble() * config.preset.bpp * hevcFactor).toInt()
                val cap = if (origTotalBitrate > 0) (origTotalBitrate * 0.92).toInt() else ideal
                ideal.coerceIn(280_000, max(350_000, cap))
            }

            // Configure Encoder
            val encFormat = MediaFormat.createVideoFormat(outMime, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, targetVideoBitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }

            encoder = try {
                MediaCodec.createEncoderByType(outMime).also {
                    it.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
            } catch (_: Exception) {
                // Fallback to H.264 if HEVC encoder rejects format
                val fallbackFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, targetVideoBitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                }
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also {
                    it.configure(fallbackFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
            }

            inputSurface = InputSurface(encoder.createInputSurface())
            inputSurface.makeCurrent()
            encoder.start()

            outputSurface = OutputSurface()
            decoder = MediaCodec.createDecoderByType(inMime)
            inVideoFormat.setInteger("rotation-degrees", 0)
            decoder.configure(inVideoFormat, outputSurface.surface, null, 0)
            decoder.start()

            videoExtractor.selectTrack(vTrack)
            if (trimStartUs > 0L) {
                videoExtractor.seekTo(trimStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            muxer = MediaMuxer(outFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotation != 0) muxer.setOrientationHint(rotation)

            var muxerVideoTrack = -1
            var muxerAudioTrack = -1
            var muxerStarted = false

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            var lastEncodedPtsUs = -1L
            val minFrameStepUs = if (targetFps < inFps) ((1_000_000L / targetFps) * 0.85).toLong() else 0L
            var lastPct = 2

            while (!encoderDone) {
                if (cancel.get()) throw InterruptedException("Cancelled")

                // 1. Feed compressed samples from extractor -> decoder
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)!!
                        val sampleSize = videoExtractor.readSampleData(inBuf, 0)
                        val sampleTime = videoExtractor.sampleTime
                        if (sampleSize < 0 || (trimEndUs > 0L && sampleTime > trimEndUs)) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, sampleTime, 0)
                            videoExtractor.advance()
                        }
                    }
                }

                // 2. Drain decoder -> render via OpenGL ES 2.0 -> encoder InputSurface
                var decoderOutputAvailable = !decoderDone
                while (decoderOutputAvailable) {
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, TIMEOUT_US)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> decoderOutputAvailable = false
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { /* ignored */ }
                        outIdx >= 0 -> {
                            val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            val ptsUs = decInfo.presentationTimeUs
                            val inRange = ptsUs >= trimStartUs && ptsUs <= trimEndUs
                            val keepFrame = decInfo.size > 0 && inRange &&
                                (minFrameStepUs == 0L || lastEncodedPtsUs < 0L || (ptsUs - lastEncodedPtsUs) >= minFrameStepUs)

                            decoder.releaseOutputBuffer(outIdx, keepFrame)
                            if (keepFrame) {
                                outputSurface.awaitNewImage()
                                outputSurface.drawImage()
                                val outPtsUs = (ptsUs - trimStartUs).coerceAtLeast(0L)
                                inputSurface.setPresentationTime(outPtsUs * 1000L)
                                inputSurface.swapBuffers()
                                lastEncodedPtsUs = ptsUs
                            }
                            if (isEos) {
                                decoderDone = true
                                decoderOutputAvailable = false
                                encoder.signalEndOfInputStream()
                            }
                        }
                    }
                }

                // 3. Drain encoder -> MediaMuxer
                var encoderOutputAvailable = true
                while (encoderOutputAvailable) {
                    val encIdx = encoder.dequeueOutputBuffer(encInfo, TIMEOUT_US)
                    when {
                        encIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> encoderOutputAvailable = false
                        encIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                muxerVideoTrack = muxer.addTrack(encoder.outputFormat)
                                if (inAudioFormat != null) {
                                    muxerAudioTrack = muxer.addTrack(inAudioFormat)
                                }
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        encIdx >= 0 -> {
                            val encodedBuf = encoder.getOutputBuffer(encIdx)
                            if (encodedBuf != null && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && encInfo.size > 0 && muxerStarted) {
                                encodedBuf.position(encInfo.offset)
                                encodedBuf.limit(encInfo.offset + encInfo.size)
                                muxer.writeSampleData(muxerVideoTrack, encodedBuf, encInfo)
                                val p = ((encInfo.presentationTimeUs * 90L) / activeDurationUs).toInt().coerceIn(2, 90)
                                if (p > lastPct) {
                                    lastPct = p
                                    onProgress(p)
                                }
                            }
                            val isEos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            encoder.releaseOutputBuffer(encIdx, false)
                            if (isEos) {
                                encoderDone = true
                                encoderOutputAvailable = false
                            }
                        }
                    }
                }
            }

            // 4. Bit-exact lossless audio stream copy (0% re-encoding)
            if (muxerStarted && muxerAudioTrack >= 0 && audioExtractor != null && aTrack >= 0) {
                onProgress(92)
                audioExtractor.selectTrack(aTrack)
                if (trimStartUs > 0L) {
                    audioExtractor.seekTo(trimStartUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                }
                val aBuf = ByteBuffer.allocate(512 * 1024)
                val aInfo = MediaCodec.BufferInfo()
                while (true) {
                    if (cancel.get()) throw InterruptedException("Cancelled")
                    val n = audioExtractor.readSampleData(aBuf, 0)
                    if (n < 0) break
                    val pts = audioExtractor.sampleTime
                    if (pts > trimEndUs) break
                    if (pts >= trimStartUs) {
                        val flags = if ((audioExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else 0
                        aInfo.set(0, n, (pts - trimStartUs).coerceAtLeast(0L), flags)
                        muxer.writeSampleData(muxerAudioTrack, aBuf, aInfo)
                    }
                    audioExtractor.advance()
                }
            }

            if (muxerStarted) {
                muxer.stop()
            } else {
                throw IOException("Encoder produced no output frames.")
            }

            onProgress(96)
            val savedUri = saveFileToMediaStore(context, outFile, outDisplayName, "video/mp4", libraryKey = "media")
            val outBytes = outFile.length()
            val savedPct = if (origBytes > 0L) (((origBytes - outBytes) * 100L) / origBytes).toInt() else 0
            onProgress(100)
            return CompressResult(savedUri, outDisplayName, origBytes, outBytes, savedPct)
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { outputSurface?.release() } catch (_: Exception) {}
            try { inputSurface?.release() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { videoExtractor.release() } catch (_: Exception) {}
            try { audioExtractor?.release() } catch (_: Exception) {}
            outFile.delete()
        }
    }
}

/**
 * Pure lossless keyframe-aligned video splitter & trimmer (MediaExtractor + MediaMuxer stream copy).
 * 0% quality loss, preserves orientation metadata, re-bases every segment to 00:00.
 */
object VideoSplitter {

    fun splitUri(
        context: Context,
        sourceUri: Uri,
        baseName: String,
        config: SplitConfig,
        cancel: AtomicBoolean,
        onProgress: (Int) -> Unit
    ): List<SplitPart> {
        val tmpIn = File(context.cacheDir, "rg_split_src_${System.currentTimeMillis()}.mp4")
        return try {
            onProgress(3)
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                BufferedOutputStream(tmpIn.outputStream(), 65536).use { out ->
                    val buf = ByteArray(65536)
                    while (true) {
                        if (cancel.get()) throw InterruptedException("Cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
            } ?: throw IOException("Could not read video for splitting.")

            splitFile(context, tmpIn, baseName, config, cancel) { pct ->
                onProgress((5 + (pct * 95) / 100).coerceIn(5, 100))
            }
        } finally {
            tmpIn.delete()
        }
    }

    private fun splitFile(
        context: Context,
        sourceFile: File,
        baseName: String,
        config: SplitConfig,
        cancel: AtomicBoolean,
        onProgress: (Int) -> Unit
    ): List<SplitPart> {
        val cleanBase = baseName.substringBeforeLast('.').ifBlank { "ReelGrab_clip" }
        var rotation = 0
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(sourceFile.path)
            rotation = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (_: Exception) {
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }

        val vExtractor = MediaExtractor()
        val aExtractor = MediaExtractor()
        val results = ArrayList<SplitPart>()

        try {
            vExtractor.setDataSource(sourceFile.path)
            aExtractor.setDataSource(sourceFile.path)

            val vTrack = (0 until vExtractor.trackCount).firstOrNull {
                vExtractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw IOException("No video track found.")
            val aTrack = (0 until aExtractor.trackCount).firstOrNull {
                aExtractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: -1

            val vFormat = vExtractor.getTrackFormat(vTrack)
            val aFormat = if (aTrack >= 0) aExtractor.getTrackFormat(aTrack) else null
            val durationUs = if (vFormat.containsKey(MediaFormat.KEY_DURATION)) {
                vFormat.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(1_000_000L)
            } else 1_000_000L

            vExtractor.selectTrack(vTrack)
            if (aTrack >= 0) aExtractor.selectTrack(aTrack)

            val ranges = ArrayList<Pair<Long, Long>>()
            if (config.mode == SplitMode.TRIM_RANGE) {
                val startUs = (config.trimStartSec.coerceAtLeast(0f) * 1_000_000f).toLong().coerceIn(0L, durationUs)
                val endUs = if (config.trimEndSec > config.trimStartSec) {
                    (config.trimEndSec * 1_000_000f).toLong().coerceIn(startUs + 200_000L, durationUs)
                } else durationUs
                ranges.add(startUs to endUs)
            } else {
                // Scan keyframes once to build clean, lossless segment boundaries
                val targetDurUs = when (config.mode) {
                    SplitMode.BY_DURATION_SEC -> (config.segmentDurationSec.coerceAtLeast(2f) * 1_000_000f).toLong()
                    SplitMode.BY_PARTS -> (durationUs / config.partCount.coerceIn(2, 20)).coerceAtLeast(1_000_000L)
                    else -> Long.MAX_VALUE
                }
                val targetSizeBytes = (config.maxSizeMb.coerceAtLeast(1f) * 1_000_000.0 * 0.92).toLong()
                val audioBps = if (aFormat != null && aFormat.containsKey(MediaFormat.KEY_BIT_RATE)) {
                    aFormat.getInteger(MediaFormat.KEY_BIT_RATE).coerceIn(32_000, 320_000)
                } else if (aFormat != null) 128_000 else 0

                val scanBuf = ByteBuffer.allocate(1 shl 20)
                var segStartUs = -1L
                var cutPtsUs = -1L
                var cutBytes = 0L
                var segVideoBytes = 0L
                var lastPtsUs = 0L

                while (true) {
                    if (cancel.get()) throw InterruptedException("Cancelled")
                    val n = vExtractor.readSampleData(scanBuf, 0)
                    if (n < 0) break
                    val pts = vExtractor.sampleTime.coerceAtLeast(0L)
                    val isSync = (vExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                    if (segStartUs < 0L) segStartUs = pts

                    val segDurUs = pts - segStartUs
                    val estAudioBytes = ((segDurUs / 1_000_000.0) * (audioBps / 8.0)).toLong()
                    val estTotalBytes = segVideoBytes + estAudioBytes

                    val shouldCut = isSync && segDurUs >= 1_000_000L && when (config.mode) {
                        SplitMode.BY_SIZE_MB -> false
                        SplitMode.BY_DURATION_SEC -> segDurUs >= targetDurUs
                        SplitMode.BY_PARTS -> segDurUs >= targetDurUs && ranges.size < config.partCount - 1
                        SplitMode.TRIM_RANGE -> false
                    }

                    if (shouldCut) {
                        ranges.add(segStartUs to pts)
                        segStartUs = pts
                        segVideoBytes = 0L
                    }
                    // Size mode: cut at the last keyframe BEFORE the cap is crossed
                    if (config.mode == SplitMode.BY_SIZE_MB) {
                        if (isSync && pts > segStartUs) { cutPtsUs = pts; cutBytes = segVideoBytes }
                        if (estTotalBytes + n > targetSizeBytes && cutPtsUs > segStartUs) {
                            ranges.add(segStartUs to cutPtsUs); segStartUs = cutPtsUs; segVideoBytes -= cutBytes
                        }
                    }
                    segVideoBytes += n
                    lastPtsUs = pts
                    vExtractor.advance()
                }
                if (segStartUs >= 0L) {
                    ranges.add(segStartUs to (max(durationUs, lastPtsUs + 50_000L)))
                }
            }

            if (ranges.isEmpty()) throw IOException("Could not determine split segments.")
            val buf = ByteBuffer.allocate(1 shl 20)
            val info = MediaCodec.BufferInfo()

            ranges.forEachIndexed { idx, (startUs, endUs) ->
                if (cancel.get()) throw InterruptedException("Cancelled")
                val partFile = File(context.cacheDir, "rg_part_${System.currentTimeMillis()}_$idx.mp4")
                val partName = if (config.mode == SplitMode.TRIM_RANGE) {
                    "${cleanBase}_trim.mp4"
                } else {
                    String.format("%s_part%02d.mp4", cleanBase, idx + 1)
                }

                try {
                    val muxer = MediaMuxer(partFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    if (rotation != 0) muxer.setOrientationHint(rotation)
                    var started = false
                    try {
                        val outV = muxer.addTrack(vFormat)
                        val outA = if (aFormat != null) muxer.addTrack(aFormat) else -1
                        muxer.start()
                        started = true

                        // Write video samples for [startUs, endUs)
                        vExtractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                        var basePtsUs = -1L
                        var vCount = 0
                        while (true) {
                            if (cancel.get()) throw InterruptedException("Cancelled")
                            val n = vExtractor.readSampleData(buf, 0)
                            if (n < 0) break
                            val pts = vExtractor.sampleTime
                            if (pts >= endUs && vCount > 0) break
                            run {
                                if (basePtsUs < 0L) basePtsUs = pts
                                val flags = if ((vExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                                } else 0
                                info.set(0, n, (pts - basePtsUs).coerceAtLeast(0L), flags)
                                muxer.writeSampleData(outV, buf, info)
                                vCount++
                            }
                            vExtractor.advance()
                        }

                        // Write matching lossless audio samples for [basePtsUs, endUs)
                        if (outA >= 0 && basePtsUs >= 0L) {
                            aExtractor.seekTo(basePtsUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                            while (true) {
                                if (cancel.get()) throw InterruptedException("Cancelled")
                                val n = aExtractor.readSampleData(buf, 0)
                                if (n < 0) break
                                val pts = aExtractor.sampleTime
                                if (pts >= endUs) break
                                if (pts >= basePtsUs) {
                                    val flags = if ((aExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                                    } else 0
                                    info.set(0, n, (pts - basePtsUs).coerceAtLeast(0L), flags)
                                    muxer.writeSampleData(outA, buf, info)
                                }
                                aExtractor.advance()
                            }
                        }
                        if (started) muxer.stop()
                    } finally {
                        try { muxer.release() } catch (_: Exception) {}
                    }

                    if (partFile.length() > 0L) {
                        val uri = saveFileToMediaStore(context, partFile, partName, "video/mp4", libraryKey = "media")
                        results.add(SplitPart(uri, partName, partFile.length()))
                    }
                } finally {
                    partFile.delete()
                }
                onProgress((((idx + 1) * 100) / ranges.size).coerceIn(10, 100))
            }
            return results
        } finally {
            try { vExtractor.release() } catch (_: Exception) {}
            try { aExtractor.release() } catch (_: Exception) {}
        }
    }
}

/** EGL14 wrapper for MediaCodec encoder input Surface (GPU zero-copy transcoding). */
private class InputSurface(private var surface: Surface?) {
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    init {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw RuntimeException("Unable to get EGL14 display")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw RuntimeException("Unable to initialize EGL14")
        }
        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, configs.size, numConfigs, 0)) {
            throw RuntimeException("Unable to find RGB888+recordable EGL config")
        }
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT) throw RuntimeException("Null EGL context")
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], surface, surfaceAttribs, 0)
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) throw RuntimeException("Null EGL surface")
    }

    fun makeCurrent() {
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw RuntimeException("eglMakeCurrent failed")
        }
    }

    fun swapBuffers(): Boolean = EGL14.eglSwapBuffers(eglDisplay, eglSurface)

    fun setPresentationTime(nsecs: Long) {
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, nsecs)
    }

    fun release() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(eglDisplay, eglSurface)
            EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(eglDisplay)
        }
        surface?.release()
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        surface = null
    }
}

/** OpenGL ES 2.0 SurfaceTexture renderer for MediaCodec decoder -> encoder Surface. */
private class OutputSurface : SurfaceTexture.OnFrameAvailableListener {
    private val frameSync = Object()
    private var frameAvailable = false
    private val textureRender = TextureRender()
    private var surfaceTexture: SurfaceTexture? = null
    var surface: Surface? = null
        private set

    init {
        textureRender.surfaceCreated()
        surfaceTexture = SurfaceTexture(textureRender.textureId).apply {
            setOnFrameAvailableListener(this@OutputSurface)
        }
        surface = Surface(surfaceTexture)
    }

    override fun onFrameAvailable(st: SurfaceTexture?) {
        synchronized(frameSync) {
            frameAvailable = true
            frameSync.notifyAll()
        }
    }

    fun awaitNewImage() {
        synchronized(frameSync) {
            var waited = 0
            while (!frameAvailable && waited < 25) {
                try {
                    frameSync.wait(100)
                } catch (ie: InterruptedException) {
                    throw ie
                }
                waited++
            }
            frameAvailable = false
        }
        surfaceTexture?.updateTexImage()
    }

    fun drawImage() {
        surfaceTexture?.let { textureRender.drawFrame(it) }
    }

    fun release() {
        surface?.release()
        surfaceTexture?.release()
        surface = null
        surfaceTexture = null
    }
}

/** Minimal GLES20 external-OES texture quad shader for GPU frame scaling. */
private class TextureRender {
    private val verticesData = floatArrayOf(
        -1.0f, -1.0f, 0f, 0f, 0f,
         1.0f, -1.0f, 0f, 1f, 0f,
        -1.0f,  1.0f, 0f, 0f, 1f,
         1.0f,  1.0f, 0f, 1f, 1f
    )
    private val vertices: FloatBuffer = ByteBuffer.allocateDirect(verticesData.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(verticesData)
            position(0)
        }
    private val mvpMatrix = FloatArray(16)
    private val stMatrix = FloatArray(16)
    private var program = 0
    var textureId = -12345
        private set
    private var mvpHandle = 0
    private var stHandle = 0
    private var posHandle = 0
    private var texHandle = 0

    init {
        Matrix.setIdentityM(stMatrix, 0)
    }

    fun surfaceCreated() {
        val vs = """
            uniform mat4 uMVPMatrix;
            uniform mat4 uSTMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTextureCoord;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = uMVPMatrix * aPosition;
                vTextureCoord = (uSTMatrix * aTextureCoord).xy;
            }
        """.trimIndent()
        val fs = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTextureCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTextureCoord);
            }
        """.trimIndent()
        program = createProgram(vs, fs)
        posHandle = GLES20.glGetAttribLocation(program, "aPosition")
        texHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
        mvpHandle = GLES20.glGetUniformLocation(program, "uMVPMatrix")
        stHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    fun drawFrame(st: SurfaceTexture) {
        st.getTransformMatrix(stMatrix)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

        vertices.position(0)
        GLES20.glVertexAttribPointer(posHandle, 3, GLES20.GL_FLOAT, false, 20, vertices)
        GLES20.glEnableVertexAttribArray(posHandle)
        vertices.position(3)
        GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 20, vertices)
        GLES20.glEnableVertexAttribArray(texHandle)

        Matrix.setIdentityM(mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(mvpHandle, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(stHandle, 1, false, stMatrix, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glFinish()
    }

    private fun loadShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }

    private fun createProgram(vs: String, fs: String): Int {
        val v = loadShader(GLES20.GL_VERTEX_SHADER, vs)
        val f = loadShader(GLES20.GL_FRAGMENT_SHADER, fs)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        return p
    }
}
