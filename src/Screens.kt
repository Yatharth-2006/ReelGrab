package com.reelgrab

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Cancellable, crash-safe extractor:
 * 1) Fast multi-stage HTTP lookup (~300-800ms, no WebView).
 * 2) Optimized hidden WebView fallback blocking non-essential resources.
 */
class Extractor(
    private val activity: Activity,
    private val code: String,
    private val callback: (JSONObject?, String) -> Unit
) {
    private val ui = Handler(Looper.getMainLooper())
    private val cancelled = AtomicBoolean(false)
    private var finished = false
    private var partial: JSONObject? = null
    private var web: WebView? = null
    private val script: String by lazy {
        try {
            activity.assets.open("extract.js").bufferedReader().use { it.readText() }.trim()
        } catch (_: Exception) {
            ""
        }
    }
    private val inject = Runnable {
        if (!cancelled.get() && !finished) {
            web?.evaluateJavascript("$script('$code')", null)
        }
    }
    private val timeout = Runnable {
        finish(null, "Instagram took too long to respond. Check your connection and try again.")
    }

    init {
        thread(name = "ReelGrab-Extract-$code") {
            val item = fromPage(code)
            ui.post {
                if (cancelled.get() || activity.isFinishing || activity.isDestroyed) return@post
                if (item != null && !item.optBoolean("partial")) {
                    finished = true
                    callback(item, "")
                } else {
                    partial = item
                    browse()
                }
            }
        }
    }

    fun cancel() {
        cancelled.set(true)
        ui.post { cleanupWebView() }
    }

    private fun browse() {
        if (cancelled.get() || finished || activity.isFinishing || activity.isDestroyed) return
        if (script.isEmpty()) {
            finish(null, "Extractor script missing.")
            return
        }
        try {
            val view = WebView(activity)
            web = view
            view.settings.apply {
                javaScriptEnabled = true
                blockNetworkImage = true
                loadsImagesAutomatically = false
                domStorageEnabled = true
                userAgentString = UA
            }
            view.addJavascriptInterface(this, "ReelGrab")
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                    val host = r.url.host.orEmpty()
                    return r.url.scheme != "https" || listOf("instagram.com", "cdninstagram.com").none { host == it || host.endsWith(".$it") }
                }

                override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                    val path = r.url.path.orEmpty().lowercase()
                    if (path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png") ||
                        path.endsWith(".webp") || path.endsWith(".woff2") || path.endsWith(".css") ||
                        path.endsWith(".mp4")
                    ) {
                        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                    }
                    return null
                }

                override fun onPageFinished(v: WebView?, url: String?) {
                    if (cancelled.get() || finished) return
                    ui.removeCallbacks(inject)
                    ui.postDelayed(inject, 200)
                }
            }
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            root?.addView(view, ViewGroup.LayoutParams(1, 1))
            ui.postDelayed(timeout, 22000)
            try {
                CookieManager.getInstance().removeAllCookies(null)
            } catch (_: Exception) {}
            view.loadUrl("https://www.instagram.com/p/$code/")
        } catch (t: Throwable) {
            finish(null, "Could not start WebView fallback (${t.javaClass.simpleName}). Try again.")
        }
    }

    @JavascriptInterface
    fun done(json: String, error: String) {
        ui.post {
            if (cancelled.get()) return@post
            val parsed = if (json.isNotEmpty()) try { JSONObject(json) } catch (_: Exception) { null } else null
            finish(parsed, error)
        }
    }

    private fun cleanupWebView() {
        ui.removeCallbacks(inject)
        ui.removeCallbacks(timeout)
        val view = web ?: return
        web = null
        try {
            view.stopLoading()
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
        } catch (_: Exception) {}
    }

    private fun finish(item: JSONObject?, error: String) {
        if (finished || cancelled.get()) return
        finished = true
        cleanupWebView()
        if (!activity.isFinishing && !activity.isDestroyed) {
            callback(item ?: partial, error)
        }
    }
}

/**
 * Minimal Material 3 Expressive Light media player with choreographed entrance/exit transitions,
 * speed control (1x / 1.5x / 2x / 0.75x), loop toggle, and share button.
 */
class PlayerActivity : Activity() {
    private lateinit var video: VideoView
    private var mediaPlayer: MediaPlayer? = null
    private val speeds = floatArrayOf(1.0f, 1.5f, 2.0f, 0.75f)
    private var speedIndex = 0
    private var looping = true

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        Palette.init(this)
        val uri: Uri? = intent?.data
        if (uri == null) {
            Toast.makeText(this, "No media to play.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val titleText = intent?.getStringExtra("title").orEmpty().ifBlank { "Preview" }
        val isAudio = intent?.getBooleanExtra("audio", false) == true ||
            uri.toString().endsWith(".m4a", ignoreCase = true)

        val root = FrameLayout(this).apply {
            setBackgroundColor(if (isAudio) Palette.SURFACE else 0xFF0E0E10.toInt())
        }

        video = VideoView(this)
        root.addView(
            video,
            FrameLayout.LayoutParams(
                if (isAudio) 1 else FrameLayout.LayoutParams.MATCH_PARENT,
                if (isAudio) 1 else FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )

        if (isAudio) {
            val audioCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(30), dp(38), dp(30), dp(38))
                background = SurfaceKit.card(this@PlayerActivity, radiusDp = 28)
                SurfaceKit.applySoftElevation(this, this@PlayerActivity, 2)

                addView(TextView(context).apply {
                    text = "♪"
                    textSize = 44f
                    gravity = Gravity.CENTER
                    setTextColor(Palette.PRIMARY)
                    background = SurfaceKit.roundRect(context, Palette.PRIMARY_CONTAINER, 44)
                }, LinearLayout.LayoutParams(dp(92), dp(92)))

                addView(TextView(context).apply {
                    text = titleText
                    textSize = 19f
                    letterSpacing = -0.015f
                    setTextColor(Palette.ON_SURFACE)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    gravity = Gravity.CENTER
                }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(20) })

                addView(TextView(context).apply {
                    text = "Lossless M4A Audio · Tap anywhere for controls"
                    textSize = 13f
                    setTextColor(Palette.ON_SURFACE_VARIANT)
                    gravity = Gravity.CENTER
                }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
            }
            root.addView(
                audioCard,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
                    leftMargin = dp(24)
                    rightMargin = dp(24)
                }
            )
            Motion.glideIn(audioCard, delayMs = 60L, offsetDp = 18f, durationMs = 420L)
        }

        // Top minimal control bar
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(14), dp(12), dp(10))
        }
        val fgColor = if (isAudio) Palette.ON_SURFACE else Color.WHITE

        fun pill(label: String, onClick: (TextView) -> Unit): TextView = TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(fgColor)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            minHeight = dp(38)
            gravity = Gravity.CENTER
            background = if (isAudio) {
                SurfaceKit.ripple(this@PlayerActivity, Palette.SURFACE_CONTAINER, 999)
            } else {
                SurfaceKit.roundRect(this@PlayerActivity, 0x66000000, 999)
            }
            Motion.attachPressSpring(this)
            setOnClickListener {
                Motion.microPop(this)
                onClick(this)
            }
        }

        bar.addView(pill("← Back") { finish() })
        bar.addView(TextView(this).apply {
            text = titleText
            textSize = 15f
            setTextColor(fgColor)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setSingleLine()
            setPadding(dp(12), 0, dp(8), 0)
        }, LinearLayout.LayoutParams(0, -2, 1f))

        bar.addView(pill("1x") { tv ->
            speedIndex = (speedIndex + 1) % speeds.size
            val s = speeds[speedIndex]
            tv.text = if (s == 1.0f) "1x" else "${s}x"
            applySpeed(s)
        }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })

        bar.addView(pill("Loop") { tv ->
            looping = !looping
            mediaPlayer?.isLooping = looping
            tv.animate().alpha(if (looping) 1f else 0.45f).setDuration(180).start()
        }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })

        if (uri.scheme == "content") {
            bar.addView(pill("Share") {
                val type = if (isAudio) "audio/mp4" else "video/mp4"
                val share = Intent(Intent.ACTION_SEND)
                    .setType(type)
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .apply { clipData = ClipData.newRawUri("media", uri) }
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try {
                    startActivity(Intent.createChooser(share, "Share media"))
                } catch (_: Exception) {}
            })
        }

        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        bar.alpha = 0f
        bar.translationY = -dp(12).toFloat()
        bar.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(360L)
            .setInterpolator(Motion.smoothOut)
            .start()

        root.setOnApplyWindowInsetsListener { _, insets ->
            val top = if (Build.VERSION.SDK_INT >= 30) {
                insets.getInsets(android.view.WindowInsets.Type.systemBars()).top
            } else {
                @Suppress("DEPRECATION") insets.systemWindowInsetTop
            }
            bar.setPadding(dp(12), top + dp(10), dp(12), dp(10))
            insets
        }
        setContentView(root)

        val controller = MediaController(this).also { it.setAnchorView(root) }
        video.setMediaController(controller)
        video.setOnPreparedListener { mp ->
            mediaPlayer = mp
            mp.isLooping = looping
            applySpeed(speeds[speedIndex])
            video.start()
            if (isAudio) controller.show(0)
        }
        video.setOnErrorListener { _, _, _ ->
            Toast.makeText(this, "Could not play this media.", Toast.LENGTH_SHORT).show()
            finish()
            true
        }
        try {
            video.setVideoURI(uri)
        } catch (_: Exception) {
            Toast.makeText(this, "Could not open media URI.", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    private fun applySpeed(speed: Float) {
        try {
            val mp = mediaPlayer ?: return
            mp.playbackParams = mp.playbackParams.setSpeed(speed)
        } catch (_: Exception) {}
    }

    override fun onPause() {
        super.onPause()
        try { video.pause() } catch (_: Exception) {}
    }

    override fun onDestroy() {
        super.onDestroy()
        mediaPlayer = null
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
