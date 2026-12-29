package com.reelgrab

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.DateUtils
import android.text.format.Formatter
import android.util.LruCache
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs

data class Item(
    val id: Long,
    val name: String,
    val size: Long,
    val time: Long,
    val uri: String? = null
) {
    val kind: String get() = when {
        name.endsWith(".m4a", ignoreCase = true) -> "audio"
        name.endsWith(".jpg", ignoreCase = true) || name.endsWith(".jpeg", ignoreCase = true) -> "photo"
        else -> "video"
    }
}

private fun mime(name: String) = when {
    name.endsWith(".m4a", ignoreCase = true) -> "audio/mp4"
    name.endsWith(".jpg", ignoreCase = true) || name.endsWith(".jpeg", ignoreCase = true) -> "image/jpeg"
    else -> "video/mp4"
}

private fun displayTitle(name: String): String {
    if (!name.startsWith("ReelGrab_")) return name.substringBeforeLast('.')
    val body = name.removePrefix("ReelGrab_").substringBeforeLast('.')
    val m = Regex("""^(.+)_([\w-]{11})(?:_(.*))?$""").find(body)
    val user = m?.groupValues?.get(1) ?: body.substringBeforeLast('_')
    val tag = m?.groupValues?.get(3).orEmpty().replace("_", " · ")
    return if (tag.isEmpty()) "@$user" else "@$user · $tag"
}

class MainActivity : Activity() {
    companion object {
        private const val REQ_PICK_COMPRESS = 401
        private const val REQ_PICK_SPLIT = 402
        private const val REQ_PICK_AUDIO = 403
    }

    private val ui = Handler(Looper.getMainLooper())
    private val allItems = ArrayList<Item>()
    private val visibleItems = ArrayList<Item>()
    private val found = HashMap<String, Post>()
    private val thumbLoading = Collections.synchronizedSet(HashSet<Long>())
    private val thumbCache = object : LruCache<Long, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap): Int = value.byteCount
    }
    private val netPool = Executors.newFixedThreadPool(2)
    private val thumbPool = Executors.newFixedThreadPool(2)
    private val hevcSupported: Boolean by lazy { isHevcEncoderSupported() }

    private var manager: DownloadManager? = null
    private var activeExtractor: Extractor? = null

    private lateinit var contentRoot: LinearLayout
    private lateinit var input: EditText
    private lateinit var searchInput: EditText
    private lateinit var searchWrap: LinearLayout
    private lateinit var button: Button
    private lateinit var paste: TextView
    private lateinit var message: TextView
    private lateinit var statsChip: TextView
    private lateinit var recentHeader: LinearLayout
    private lateinit var filterRow: LinearLayout
    private lateinit var filterScroll: HorizontalScrollView
    private lateinit var aboutTitle: TextView
    private lateinit var aboutBadge: TextView
    private lateinit var aboutCaption: TextView
    private lateinit var quickActions: LinearLayout
    private lateinit var cover: ImageView
    private lateinit var playOverlay: TextView
    private lateinit var card: LinearLayout
    private lateinit var empty: LinearLayout
    private lateinit var list: ListView
    private lateinit var pulse: ObjectAnimator
    private lateinit var solidPrimary: Drawable
    private lateinit var solidSuccess: Drawable
    private lateinit var filling: Drawable
    private lateinit var fill: ClipDrawable
    private var qualityPillView: TextView? = null

    private val filterChips = HashMap<String, TextView>()
    private var activeFilter = "all"
    private var searchQuery = ""
    private var loading = false
    private var wanted: String? = null
    private var saved = ""
    private var watching = -1L
    private var percent = 0
    private var celebrating = false
    private var waiting = false
    private var receiverRegistered = false
    private var lastPasteIsClear = false
    private var animateListBatch = true
    private var listLoaded = false

    // Default download quality is strictly Best / Original (zero re-encoding)
    private var downloadConfig = CompressConfig(preset = QualityPreset.ORIGINAL)

    // Active media processing job state (compress / split / audio extraction)
    private var jobStage: String? = null
    private var jobPercent = 0
    private var jobCancel: AtomicBoolean? = null

    private val debounceLookup = Runnable { lookup() }

    private val poll = object : Runnable {
        override fun run() {
            refresh()
            if (watching != -1L) ui.postDelayed(this, 350)
        }
    }

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == DownloadManager.ACTION_DOWNLOAD_COMPLETE) {
                ui.post { refresh() }
            }
        }
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = visibleItems.size
        override fun getItem(i: Int): Any = visibleItems[i]
        override fun getItemId(i: Int) = visibleItems[i].id
        override fun getView(i: Int, old: View?, parent: ViewGroup?) = row(visibleItems[i], old, i)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        Palette.init(this)
        manager = getSystemService(DOWNLOAD_SERVICE) as? DownloadManager
        watching = state?.getLong("watching", -1L) ?: -1L
        activeFilter = state?.getString("filter") ?: "all"

        contentRoot = column().apply {
            setBackgroundColor(Palette.SURFACE)
            setPadding(dp(20), dp(16), dp(20), 0)
            // Smooth, calm automatic layout transitions whenever Preview Card, Search, or Banner expands/collapses
            layoutTransition = Motion.smoothLayoutTransition()
        }

        // Top App Bar — calm, minimal, generous breathing room
        val topBar = line().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(column().apply {
                addView(text("ReelGrab", 29f, Palette.ON_SURFACE).apply {
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    letterSpacing = -0.025f
                })
                statsChip = text("Fast saver · Compressor · Splitter", 12f, Palette.ON_SURFACE_VARIANT).apply {
                    fontFeatureSettings = "tnum"
                }
                addView(statsChip)
            }, LinearLayout.LayoutParams(0, -2, 1f))

            addView(tonalPill("Tools", Palette.PRIMARY_CONTAINER, Palette.ON_PRIMARY_CONTAINER) {
                openToolsMenu()
            }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
            addView(tonalPill("History", Palette.SURFACE_CONTAINER, Palette.PRIMARY) { history() })
        }
        contentRoot.addView(topBar, LinearLayout.LayoutParams(-1, -2))

        val devCredit = text("Developed by github.com/Yatharth-2006", 12.5f, Palette.PRIMARY).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, dp(4), 0, 0)
            Motion.attachPressSpring(this, 0.97f)
            setOnClickListener {
                launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Yatharth-2006")))
            }
        }
        contentRoot.addView(devCredit, LinearLayout.LayoutParams(-2, -2))
        Analytics.attach(this, contentRoot)

        // URL Input Card (pure white elevated card, hairline outline, generous height)
        input = EditText(this).apply {
            hint = "Paste Instagram reel, post, or carousel link"
            setHintTextColor(Palette.ON_SURFACE_VARIANT)
            setTextColor(Palette.ON_SURFACE)
            textSize = 15f
            setSingleLine()
            background = null
            setPadding(dp(16), 0, dp(8), 0)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        paste = tonalPill("Paste", Palette.PRIMARY_CONTAINER, Palette.ON_PRIMARY_CONTAINER) {
            if (input.length() > 0) {
                activeExtractor?.cancel()
                loading = false
                wanted = null
                input.setText("")
            } else {
                fromClipboard(true)
            }
        }
        val inputCard = line().apply {
            background = SurfaceKit.card(this@MainActivity, radiusDp = 22)
            SurfaceKit.applySoftElevation(this, this@MainActivity, 1)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(8), dp(4))
            addView(input, LinearLayout.LayoutParams(0, dp(54), 1f))
            addView(paste, LinearLayout.LayoutParams(-2, dp(42)))
        }
        contentRoot.addView(inputCard, margin(-2, 18))

        // Preview Card (concentric 24dp outer / 14dp inner cover, animated reveal)
        cover = ImageView(this).apply {
            background = SurfaceKit.roundRect(this@MainActivity, Palette.SURFACE_CONTAINER, 14)
            clipToOutline = true
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "Preview media"
        }
        playOverlay = text("▶", 18f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            background = SurfaceKit.roundRect(this@MainActivity, 0x88000000.toInt(), 999)
            visibility = View.GONE
        }
        val coverFrame = FrameLayout(this).apply {
            addView(cover, FrameLayout.LayoutParams(dp(84), dp(120)))
            addView(playOverlay, FrameLayout.LayoutParams(dp(38), dp(38), Gravity.CENTER))
        }
        aboutTitle = text("", 15.5f, Palette.ON_SURFACE).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = -0.01f
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
        }
        aboutBadge = text("", 11f, Palette.ON_PRIMARY_CONTAINER).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = SurfaceKit.roundRect(this@MainActivity, Palette.PRIMARY_CONTAINER, 999)
            setPadding(dp(9), dp(3), dp(9), dp(3))
            fontFeatureSettings = "tnum"
        }
        aboutCaption = text("", 13f, Palette.ON_SURFACE_VARIANT).apply {
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        quickActions = line().apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val quickScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(quickActions)
        }
        card = column().apply {
            background = SurfaceKit.card(this@MainActivity, radiusDp = 24)
            SurfaceKit.applySoftElevation(this, this@MainActivity, 1)
            setPadding(dp(14), dp(14), dp(14), dp(12))
            visibility = View.GONE

            val topRow = line().apply {
                addView(coverFrame, LinearLayout.LayoutParams(dp(84), dp(120)))
                addView(column().apply {
                    setPadding(dp(14), 0, 0, 0)
                    addView(line().apply {
                        gravity = Gravity.CENTER_VERTICAL
                        addView(aboutTitle, LinearLayout.LayoutParams(0, -2, 1f))
                        addView(aboutBadge, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) })
                    })
                    addView(aboutCaption, margin(-2, 6))
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            addView(topRow)
            addView(quickScroll, margin(-2, 12))
        }
        contentRoot.addView(card, margin(-2, 14))

        // Primary Full-Pill CTA Button (M3 Expressive shape-morphs to 16dp squircle while active)
        solidPrimary = SurfaceKit.primaryCta(this, 999)
        solidSuccess = SurfaceKit.roundRect(this, Palette.TERTIARY, 999)
        fill = ClipDrawable(SurfaceKit.roundRect(this, Palette.PRIMARY_CONTAINER, 16), Gravity.LEFT, ClipDrawable.HORIZONTAL)
        filling = LayerDrawable(arrayOf<Drawable>(SurfaceKit.roundRect(this, Palette.SURFACE_CONTAINER, 16), fill))
        button = Button(this).apply {
            isAllCaps = false
            textSize = 15.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            stateListAnimator = null
            minHeight = dp(54)
            Motion.attachPressSpring(this, 0.965f)
        }
        pulse = ObjectAnimator.ofFloat(button, "alpha", 1f, 0.56f).setDuration(550).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
        }
        contentRoot.addView(button, margin(dp(54), 14))

        // Status / Error Banner
        message = text("", 13f, Palette.ON_ERROR_CONTAINER).apply {
            background = SurfaceKit.roundRect(this@MainActivity, Palette.ERROR_CONTAINER, 14)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            visibility = View.GONE
        }
        contentRoot.addView(message, margin(-2, 10))

        // Saved Library Header + Animated Search toggle
        recentHeader = line().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(text("Saved Library", 16f, Palette.ON_SURFACE).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                letterSpacing = -0.01f
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(tonalPill("Search", Palette.SURFACE_CONTAINER, Palette.ON_SURFACE_VARIANT) {
                val show = searchWrap.visibility != View.VISIBLE
                searchWrap.visibility = if (show) View.VISIBLE else View.GONE
                if (show) {
                    Motion.glideIn(searchWrap, offsetDp = 8f, durationMs = 260L)
                    searchInput.requestFocus()
                } else {
                    searchInput.setText("")
                }
            })
        }
        contentRoot.addView(recentHeader, margin(-2, 22))

        // Collapsible Library Search Bar
        searchInput = EditText(this).apply {
            hint = "Filter by @username or filename…"
            setHintTextColor(Palette.ON_SURFACE_VARIANT)
            setTextColor(Palette.ON_SURFACE)
            textSize = 14f
            setSingleLine()
            background = null
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        searchWrap = line().apply {
            background = SurfaceKit.card(this@MainActivity, radiusDp = 16)
            visibility = View.GONE
            addView(searchInput, LinearLayout.LayoutParams(0, dp(44), 1f))
        }
        contentRoot.addView(searchWrap, margin(-2, 8))

        // Expressive Shape-Morphing Filter Chips Row
        filterRow = line().apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        listOf("all" to "All", "video" to "Videos", "audio" to "Audio", "photo" to "Photos").forEach { (key, label) ->
            val chip = text(label, 12.5f, Palette.ON_SURFACE_VARIANT).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                fontFeatureSettings = "tnum"
                setPadding(dp(14), dp(8), dp(14), dp(8))
                Motion.attachPressSpring(this, 0.95f)
                setOnClickListener {
                    if (activeFilter != key) {
                        activeFilter = key
                        animateListBatch = true
                        Motion.microPop(this)
                        applyFilters()
                    }
                }
            }
            filterChips[key] = chip
            filterRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        }
        filterScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(filterRow)
        }
        contentRoot.addView(filterScroll, margin(-2, 10))

        // Empty State
        empty = column().apply {
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
            val iconRes = resources.getIdentifier("icon_fg", "drawable", packageName)
            if (iconRes != 0) {
                addView(ImageView(context).apply {
                    setImageResource(iconRes)
                    imageTintList = ColorStateList.valueOf(Palette.PRIMARY)
                    background = SurfaceKit.roundRect(context, Palette.PRIMARY_CONTAINER, 28)
                    setPadding(dp(14), dp(14), dp(14), dp(14))
                }, LinearLayout.LayoutParams(dp(80), dp(80)))
            }
            addView(text("Nothing saved yet", 18f, Palette.ON_SURFACE).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                letterSpacing = -0.015f
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(18) })
            addView(text(
                "Paste an Instagram link above to download in best or compressed quality, or tap Tools to compress & split any device video.",
                13.5f,
                Palette.ON_SURFACE_VARIANT
            ).apply {
                gravity = Gravity.CENTER
                setLineSpacing(dp(3).toFloat(), 1f)
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
        }
        contentRoot.addView(empty, LinearLayout.LayoutParams(-1, 0, 1f))

        // Downloads ListView
        list = ListView(this).apply {
            divider = null
            dividerHeight = dp(10)
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, dp(8), 0, dp(26))
            adapter = this@MainActivity.adapter
        }
        contentRoot.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))

        // Edge-to-edge WindowInsets safe padding
        contentRoot.setOnApplyWindowInsetsListener { v, insets ->
            val (top, bottom) = if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                bars.top to bars.bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetTop to insets.systemWindowInsetBottom
            }
            v.setPadding(dp(20), top + dp(16), dp(20), bottom)
            insets
        }
        setContentView(contentRoot)

        // Choreographed staggered launch entrance (calm, editorial Apple/OpenAI cadence)
        if (state == null) {
            Motion.glideIn(topBar, delayMs = 0L, offsetDp = 10f, durationMs = 380L)
            Motion.glideIn(devCredit, delayMs = 25L, offsetDp = 8f, durationMs = 380L)
            Motion.glideIn(inputCard, delayMs = 55L, offsetDp = 14f, durationMs = 420L)
            Motion.glideIn(button, delayMs = 110L, offsetDp = 14f, durationMs = 420L)
            Motion.glideIn(empty, delayMs = 165L, offsetDp = 16f, durationMs = 440L)
        }

        // Listeners
        button.setOnClickListener {
            when {
                jobStage != null -> {
                    jobCancel?.set(true)
                    Toast.makeText(this, "Cancelling…", Toast.LENGTH_SHORT).show()
                }
                watching != -1L -> {
                    try { manager?.remove(watching) } catch (_: Exception) {}
                    watching = -1L
                    render()
                }
                else -> {
                    wanted = current()
                    setBanner("")
                    render()
                    lookup()
                }
            }
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: Editable?) {
                setBanner("")
                wanted = null
                preview()
                render()
                ui.removeCallbacks(debounceLookup)
                if (current() != null) ui.postDelayed(debounceLookup, 250)
            }
        })
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: Editable?) {
                searchQuery = e?.toString().orEmpty().trim().lowercase()
                applyFilters()
            }
        })

        try {
            val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(downloadReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(downloadReceiver, filter)
            }
            receiverRegistered = true
        } catch (_: Exception) {}

        render()
        if (state == null) shared(intent)
    }

    private fun current(): String? = shortcode(input.text?.toString())

    private fun setBanner(msg: String, isError: Boolean = true) {
        if (msg.isBlank()) {
            message.visibility = View.GONE
            message.text = ""
        } else {
            val wasHidden = message.visibility != View.VISIBLE
            message.text = msg
            message.setTextColor(if (isError) Palette.ON_ERROR_CONTAINER else Palette.ON_SURFACE_VARIANT)
            message.background = SurfaceKit.roundRect(
                this,
                if (isError) Palette.ERROR_CONTAINER else Palette.SURFACE_CONTAINER,
                14
            )
            message.visibility = View.VISIBLE
            if (wasHidden) Motion.glideIn(message, offsetDp = 8f, durationMs = 280L)
        }
    }

    /** Opens local Video Studio tools. */
    private fun openToolsMenu() {
        if (jobStage != null) {
            Toast.makeText(this, "Finish or cancel the active job first.", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = listOf(
            "Compress any device video (Hardware GPU)",
            "Split / Trim any device video (Lossless)",
            "Extract lossless audio (M4A) from video",
            "Default download quality · ${downloadConfig.pillLabel()}"
        )
        sheet("Video Studio", labels, subtitle = "Hardware-accelerated compression & lossless splitting") { i ->
            when (i) {
                0 -> pickDeviceVideo(REQ_PICK_COMPRESS)
                1 -> pickDeviceVideo(REQ_PICK_SPLIT)
                2 -> pickDeviceVideo(REQ_PICK_AUDIO)
                3 -> showCompressDialog(
                    title = "Download Quality",
                    subtitle = "Default is Original (Best quality). Pick a compressed preset to shrink videos automatically while downloading.",
                    initial = downloadConfig,
                    allowOriginal = true,
                    actionLabel = "Apply"
                ) { cfg ->
                    downloadConfig = cfg
                    updateQualityPill()
                    render()
                    Toast.makeText(this, "Download quality: ${cfg.pillLabel()}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun pickDeviceVideo(reqCode: Int) {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "video/*"
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, reqCode)
        } catch (_: Exception) {
            setBanner("Could not open video picker on this device.")
        }
    }

    @Deprecated("Legacy Activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_PICK_COMPRESS -> openLocalCompressFlow(uri, null)
            REQ_PICK_SPLIT -> openLocalSplitFlow(uri, null)
            REQ_PICK_AUDIO -> runLocalAudioExtract(uri, null)
        }
    }

    private fun lookup() {
        val code = current() ?: return
        if (found.containsKey(code)) {
            preview()
            if (code == wanted) choose(code)
            return
        }
        activeExtractor?.cancel()
        loading = true
        render()
        activeExtractor = Extractor(this, code) { item, error ->
            loading = false
            activeExtractor = null
            if (item != null) {
                val post = Post(item)
                found[code] = post
                Library.add(
                    this,
                    "links",
                    JSONObject().put("id", code).put("user", post.user).put("time", System.currentTimeMillis())
                )
                if (code == current()) {
                    preview()
                    if (code == wanted) choose(code) else render()
                }
            } else if (code == current()) {
                wanted = null
                setBanner(error.ifBlank { "Could not load this Instagram link." })
                render()
            }
        }
    }

    private fun updateQualityPill() {
        qualityPillView?.let {
            it.text = "Quality: ${downloadConfig.pillLabel()} ▾"
            Motion.microPop(it)
        }
    }

    private fun preview() {
        val code = current()
        val post = code?.let { found[it] }
        val wasHidden = card.visibility != View.VISIBLE
        card.visibility = if (post == null) View.GONE else View.VISIBLE
        if (post == null || code == card.tag) return
        card.tag = code
        if (wasHidden) Motion.glideIn(card, offsetDp = 14f, durationMs = 380L)

        aboutTitle.text = "@${post.user}"
        aboutBadge.text = post.typeBadge
        aboutCaption.text = post.caption.ifBlank { "No caption" }
        playOverlay.visibility = if (post.videos.isNotEmpty()) View.VISIBLE else View.GONE

        cover.setImageBitmap(null)
        cover.setOnClickListener {
            post.videos.firstOrNull()?.let {
                launch(
                    Intent(this, PlayerActivity::class.java)
                        .setData(Uri.parse(it.second))
                        .putExtra("title", "@${post.user}")
                )
            }
        }

        quickActions.removeAllViews()
        qualityPillView = null
        var pillIdx = 0
        fun addAnimatedPill(v: View, rightSpace: Boolean = true) {
            quickActions.addView(v, LinearLayout.LayoutParams(-2, -2).apply {
                if (rightSpace) rightMargin = dp(8)
            })
            Motion.glideIn(v, delayMs = 45L + pillIdx * 35L, offsetDp = 8f, durationMs = 300L)
            pillIdx++
        }

        if (post.videos.isNotEmpty()) {
            val qPill = tonalPill("Quality: ${downloadConfig.pillLabel()} ▾", Palette.PRIMARY_CONTAINER, Palette.ON_PRIMARY_CONTAINER) {
                showCompressDialog(
                    title = "Download Quality",
                    subtitle = "Original (Best) is default. Choose a preset or Target MB to compress during download.",
                    initial = downloadConfig,
                    allowOriginal = true,
                    actionLabel = "Use Quality"
                ) { cfg ->
                    downloadConfig = cfg
                    updateQualityPill()
                    render()
                }
            }
            qualityPillView = qPill
            addAnimatedPill(qPill)

            addAnimatedPill(tonalPill("Audio M4A", Palette.SECONDARY_CONTAINER, Palette.ON_SECONDARY_CONTAINER) {
                saved = code
                audio(post.videos.last().second, "ReelGrab_${post.user}_$code.m4a")
            })
        }
        if (post.caption.isNotEmpty()) {
            addAnimatedPill(tonalPill("Copy caption", Palette.SURFACE_CONTAINER, Palette.ON_SURFACE) {
                copyText(post.caption, "Caption copied")
            })
        }
        if (post.cover.isNotEmpty()) {
            addAnimatedPill(tonalPill("Cover JPG", Palette.SURFACE_CONTAINER, Palette.ON_SURFACE) {
                saved = code
                enqueue(post.cover, "ReelGrab_${post.user}_$code.jpg")
            }, rightSpace = false)
        }

        if (post.cover.isNotEmpty() && !netPool.isShutdown) {
            netPool.execute {
                try {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                    val image = connect(post.cover, UA, 6000, 10000).inputStream.use {
                        BitmapFactory.decodeStream(it, null, opts)
                    }
                    ui.post {
                        if (code == card.tag && image != null) {
                            cover.setImageBitmap(image)
                            Motion.revealImage(cover)
                        }
                    }
                } catch (_: Exception) {}
            }
        }
    }

    private fun choose(code: String) {
        wanted = null
        render()
        val post = found[code] ?: return
        val base = "ReelGrab_${post.user}_$code"

        if (post.isCarousel) {
            val labels = ArrayList<String>()
            labels.add("Download all ${post.slides.size} carousel items (Best quality)")
            post.slides.forEachIndexed { idx, slide ->
                val kind = if (slide.isVideo) "Video (${slide.bestLabel})" else "Photo (JPG)"
                labels.add("Slide ${idx + 1} · $kind")
            }
            if (post.videos.isNotEmpty()) labels.add("Audio only from first video (M4A)")
            sheet("Choose carousel media", labels) { i ->
                saved = code
                when {
                    i == 0 -> {
                        var count = 0
                        post.slides.forEachIndexed { idx, slide ->
                            val url = slide.videos.firstOrNull()?.second ?: slide.cover
                            val ext = if (slide.isVideo) "mp4" else "jpg"
                            if (url.isNotEmpty()) {
                                enqueue(url, "${base}_${idx + 1}.$ext")
                                count++
                            }
                        }
                        if (count > 0) Toast.makeText(this, "Queued $count carousel items", Toast.LENGTH_SHORT).show()
                    }
                    i <= post.slides.size -> {
                        val slide = post.slides[i - 1]
                        val url = slide.videos.firstOrNull()?.second ?: slide.cover
                        val ext = if (slide.isVideo) "mp4" else "jpg"
                        if (url.isNotEmpty()) {
                            if (slide.isVideo && downloadConfig.preset != QualityPreset.ORIGINAL) {
                                startDownloadAndCompress(url, "${base}_$i.mp4", downloadConfig)
                            } else {
                                enqueue(url, "${base}_$i.$ext")
                            }
                        }
                    }
                    else -> {
                        post.videos.lastOrNull()?.let { audio(it.second, "$base.m4a") }
                    }
                }
            }
            return
        }

        val options = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()

        post.videos.forEachIndexed { idx, (label, url) ->
            val qTag = if (idx == 0 && downloadConfig.preset == QualityPreset.ORIGINAL) {
                "$label · Original (Best)"
            } else if (downloadConfig.preset == QualityPreset.ORIGINAL) {
                "$label · Original"
            } else {
                "$label → ${downloadConfig.pillLabel()}"
            }
            options.add("Video · $qTag")
            actions.add {
                saved = code
                if (downloadConfig.preset == QualityPreset.ORIGINAL) {
                    enqueue(url, "$base.mp4")
                } else {
                    startDownloadAndCompress(url, "$base.mp4", downloadConfig)
                }
            }
        }

        if (post.videos.isNotEmpty()) {
            val bestUrl = post.videos.first().second
            options.add("Download & Compress (Custom quality / Target MB)…")
            actions.add {
                saved = code
                val defaultCustom = if (downloadConfig.preset == QualityPreset.ORIGINAL) {
                    CompressConfig(preset = QualityPreset.BALANCED_720P)
                } else downloadConfig
                showCompressDialog(
                    title = "Download & Compress",
                    subtitle = "Choose target quality or MB limit for @${post.user}'s video.",
                    initial = defaultCustom,
                    allowOriginal = true,
                    actionLabel = "Download"
                ) { cfg ->
                    if (cfg.preset == QualityPreset.ORIGINAL) {
                        enqueue(bestUrl, "$base.mp4")
                    } else {
                        startDownloadAndCompress(bestUrl, "$base.mp4", cfg)
                    }
                }
            }
            options.add("Audio only (Lossless M4A)")
            actions.add {
                saved = code
                audio(post.videos.last().second, "$base.m4a")
            }
        }
        if (post.cover.isNotEmpty()) {
            options.add("Cover image (JPG)")
            actions.add {
                saved = code
                enqueue(post.cover, "$base.jpg")
            }
        }
        if (options.isEmpty()) {
            setBanner("Nothing downloadable found in this post.")
            return
        }
        sheet("Choose download quality", options) { i -> actions[i]() }
    }

    /** Animated M3 Expressive Light Compression Modal. */
    private fun showCompressDialog(
        title: String,
        subtitle: String,
        initial: CompressConfig,
        allowOriginal: Boolean,
        actionLabel: String,
        onConfirm: (CompressConfig) -> Unit
    ) {
        val presets = if (allowOriginal) {
            QualityPreset.values().toList()
        } else {
            QualityPreset.values().filter { it != QualityPreset.ORIGINAL }
        }
        var selectedPreset = if (!allowOriginal && initial.preset == QualityPreset.ORIGINAL) {
            QualityPreset.BALANCED_720P
        } else {
            initial.preset
        }
        var targetMb = initial.targetMb
        var useHevc = initial.useHevc && hevcSupported
        var keepAudio = initial.keepAudio

        val body = column().apply {
            layoutTransition = Motion.smoothLayoutTransition()
        }
        body.addView(text(subtitle, 13f, Palette.ON_SURFACE_VARIANT))

        val presetViews = HashMap<QualityPreset, LinearLayout>()
        val targetBox = column().apply {
            background = SurfaceKit.roundRect(this@MainActivity, Palette.SURFACE_LOW, 16)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            visibility = if (selectedPreset == QualityPreset.TARGET_MB) View.VISIBLE else View.GONE
        }

        val mbInput = EditText(this).apply {
            hint = "Target MB (e.g. 8.4)"
            setText(formatMbValue(targetMb))
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(Palette.ON_SURFACE)
            setHintTextColor(Palette.ON_SURFACE_VARIANT)
            textSize = 14f
            background = SurfaceKit.roundRect(this@MainActivity, Palette.SURFACE_LOWEST, 12, Palette.OUTLINE_VARIANT)
            setPadding(dp(12), dp(9), dp(12), dp(9))
        }
        targetBox.addView(text("Quick platform targets", 12f, Palette.ON_SURFACE_VARIANT).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        val quickMbRow = line().apply { gravity = Gravity.CENTER_VERTICAL }
        listOf("8.4 MB" to 8.4f, "9.5 MB Discord" to 9.5f, "15 MB WhatsApp" to 15f, "20 MB Email" to 20f).forEach { (lbl, v) ->
            quickMbRow.addView(
                tonalPill(lbl, Palette.PRIMARY_CONTAINER, Palette.ON_PRIMARY_CONTAINER) {
                    targetMb = v
                    mbInput.setText(formatMbValue(v))
                },
                LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) }
            )
        }
        targetBox.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(quickMbRow)
        }, margin(-2, 8))
        targetBox.addView(mbInput, margin(-2, 8))

        fun refreshPresetCards() {
            presetViews.forEach { (preset, cardView) ->
                val isSel = preset == selectedPreset
                cardView.background = if (isSel) {
                    SurfaceKit.roundRect(this, Palette.PRIMARY_CONTAINER, 16, Palette.PRIMARY, 1)
                } else {
                    SurfaceKit.roundRect(this, Palette.SURFACE_LOW, 16, Palette.OUTLINE_VARIANT, 1)
                }
                (cardView.getChildAt(0) as? TextView)?.setTextColor(
                    if (isSel) Palette.ON_PRIMARY_CONTAINER else Palette.ON_SURFACE
                )
            }
            targetBox.visibility = if (selectedPreset == QualityPreset.TARGET_MB) View.VISIBLE else View.GONE
        }

        presets.forEachIndexed { idx, preset ->
            val rowCard = column().apply {
                setPadding(dp(14), dp(11), dp(14), dp(11))
                addView(text(preset.title, 14f, Palette.ON_SURFACE).apply {
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                })
                addView(text(preset.subtitle, 12f, Palette.ON_SURFACE_VARIANT))
                Motion.attachPressSpring(this, 0.975f)
                setOnClickListener {
                    selectedPreset = preset
                    Motion.microPop(this)
                    refreshPresetCards()
                }
            }
            presetViews[preset] = rowCard
            body.addView(rowCard, margin(-2, 8))
            Motion.glideIn(rowCard, delayMs = 40L + idx * 24L, offsetDp = 8f, durationMs = 300L)
        }
        body.addView(targetBox, margin(-2, 8))

        val audioCheck = CheckBox(this).apply {
            text = "Keep lossless original audio (0% audio loss)"
            isChecked = keepAudio
            setTextColor(Palette.ON_SURFACE)
            textSize = 13f
            setOnCheckedChangeListener { _, checked -> keepAudio = checked }
        }
        body.addView(audioCheck, margin(-2, 10))

        if (hevcSupported) {
            val hevcCheck = CheckBox(this).apply {
                text = "Use H.265 / HEVC encoder (~30% smaller files)"
                isChecked = useHevc
                setTextColor(Palette.ON_SURFACE)
                textSize = 13f
                setOnCheckedChangeListener { _, checked -> useHevc = checked }
            }
            body.addView(hevcCheck, margin(-2, 2))
        }

        refreshPresetCards()

        SurfaceKit.showCustomModal(this, title, body, actionLabel) {
            val parsedMb = mbInput.text?.toString()?.toFloatOrNull()
            if (parsedMb != null && parsedMb >= 0.5f) targetMb = parsedMb
            onConfirm(
                CompressConfig(
                    preset = selectedPreset,
                    targetMb = targetMb.coerceIn(0.5f, 4000f),
                    useHevc = useHevc,
                    keepAudio = keepAudio
                )
            )
        }
    }

    /** Animated M3 Expressive Light Split / Trim Modal. */
    private fun showSplitDialog(info: VideoInfo, onConfirm: (SplitConfig) -> Unit) {
        var mode = SplitMode.BY_SIZE_MB
        val durSec = (info.durationMs / 1000f).coerceAtLeast(1f)
        val sizeStr = if (info.sizeBytes > 0) Formatter.formatShortFileSize(this, info.sizeBytes) else "Unknown size"

        val body = column().apply {
            layoutTransition = Motion.smoothLayoutTransition()
        }
        body.addView(
            text(
                "${info.displayWidth}×${info.displayHeight} · ${formatDurationShort(info.durationMs)} · $sizeStr\nLossless keyframe stream copy (0% quality loss).",
                12.5f,
                Palette.ON_SURFACE_VARIANT
            ).apply { fontFeatureSettings = "tnum" }
        )

        val modeRow = line().apply { gravity = Gravity.CENTER_VERTICAL }
        val modeChips = HashMap<SplitMode, TextView>()
        val paramLabel = text("", 13.5f, Palette.ON_SURFACE).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val quickRow = line().apply { gravity = Gravity.CENTER_VERTICAL }
        val singleInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(Palette.ON_SURFACE)
            setHintTextColor(Palette.ON_SURFACE_VARIANT)
            textSize = 14f
            background = SurfaceKit.roundRect(this@MainActivity, Palette.SURFACE_LOWEST, 12, Palette.OUTLINE_VARIANT)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        val trimRow = line().apply {
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        val startInput = EditText(this).apply {
            hint = "Start (sec)"
            setText("0")
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(Palette.ON_SURFACE)
            textSize = 14f
            background = SurfaceKit.roundRect(this@MainActivity, Palette.SURFACE_LOWEST, 12, Palette.OUTLINE_VARIANT)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val endInput = EditText(this).apply {
            hint = "End (sec)"
            setText(formatMbValue(durSec))
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(Palette.ON_SURFACE)
            textSize = 14f
            background = SurfaceKit.roundRect(this@MainActivity, Palette.SURFACE_LOWEST, 12, Palette.OUTLINE_VARIANT)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        trimRow.addView(startInput, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
        trimRow.addView(endInput, LinearLayout.LayoutParams(0, -2, 1f))

        fun renderMode() {
            modeChips.forEach { (m, tv) ->
                val sel = m == mode
                tv.setTextColor(if (sel) Palette.ON_PRIMARY_CONTAINER else Palette.ON_SURFACE_VARIANT)
                tv.background = if (sel) {
                    SurfaceKit.roundRect(this, Palette.PRIMARY_CONTAINER, 12)
                } else {
                    SurfaceKit.roundRect(this, Palette.SURFACE_LOW, 999, Palette.OUTLINE_VARIANT)
                }
            }
            quickRow.removeAllViews()
            when (mode) {
                SplitMode.BY_SIZE_MB -> {
                    paramLabel.text = "Max size per part (MB)"
                    singleInput.visibility = View.VISIBLE
                    trimRow.visibility = View.GONE
                    singleInput.setText("15")
                    listOf("8.4 MB" to "8.4", "15 MB WhatsApp" to "15", "25 MB" to "25", "50 MB" to "50").forEach { (lbl, v) ->
                        quickRow.addView(
                            tonalPill(lbl, Palette.SURFACE_CONTAINER, Palette.ON_SURFACE) { singleInput.setText(v) },
                            LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) }
                        )
                    }
                }
                SplitMode.BY_DURATION_SEC -> {
                    paramLabel.text = "Segment duration (seconds)"
                    singleInput.visibility = View.VISIBLE
                    trimRow.visibility = View.GONE
                    singleInput.setText("30")
                    listOf("15s Story" to "15", "30s Status" to "30", "60s Reel" to "60").forEach { (lbl, v) ->
                        quickRow.addView(
                            tonalPill(lbl, Palette.SURFACE_CONTAINER, Palette.ON_SURFACE) { singleInput.setText(v) },
                            LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) }
                        )
                    }
                }
                SplitMode.BY_PARTS -> {
                    paramLabel.text = "Number of equal parts (2–20)"
                    singleInput.visibility = View.VISIBLE
                    trimRow.visibility = View.GONE
                    singleInput.setText("2")
                    listOf("2 parts" to "2", "3 parts" to "3", "4 parts" to "4", "6 parts" to "6").forEach { (lbl, v) ->
                        quickRow.addView(
                            tonalPill(lbl, Palette.SURFACE_CONTAINER, Palette.ON_SURFACE) { singleInput.setText(v) },
                            LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) }
                        )
                    }
                }
                SplitMode.TRIM_RANGE -> {
                    paramLabel.text = "Trim range in seconds (0 to ${formatMbValue(durSec)}s)"
                    singleInput.visibility = View.GONE
                    trimRow.visibility = View.VISIBLE
                }
            }
        }

        listOf(
            SplitMode.BY_SIZE_MB to "By Size (MB)",
            SplitMode.BY_DURATION_SEC to "By Duration",
            SplitMode.BY_PARTS to "Equal Parts",
            SplitMode.TRIM_RANGE to "Trim"
        ).forEach { (m, lbl) ->
            val chip = text(lbl, 12f, Palette.ON_SURFACE_VARIANT).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                Motion.attachPressSpring(this, 0.95f)
                setOnClickListener {
                    mode = m
                    Motion.microPop(this)
                    renderMode()
                }
            }
            modeChips[m] = chip
            modeRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
        }

        body.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(modeRow)
        }, margin(-2, 12))
        body.addView(paramLabel, margin(-2, 12))
        body.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(quickRow)
        }, margin(-2, 8))
        body.addView(singleInput, margin(-2, 8))
        body.addView(trimRow, margin(-2, 8))

        renderMode()

        SurfaceKit.showCustomModal(this, "Split / Trim Video", body, "Start") {
            val v = singleInput.text?.toString()?.toFloatOrNull() ?: 15f
            val cfg = when (mode) {
                SplitMode.BY_SIZE_MB -> SplitConfig(mode, maxSizeMb = v.coerceIn(1f, 2000f))
                SplitMode.BY_DURATION_SEC -> SplitConfig(mode, segmentDurationSec = v.coerceIn(2f, 3600f))
                SplitMode.BY_PARTS -> SplitConfig(mode, partCount = v.toInt().coerceIn(2, 20))
                SplitMode.TRIM_RANGE -> SplitConfig(
                    mode,
                    trimStartSec = (startInput.text?.toString()?.toFloatOrNull() ?: 0f).coerceAtLeast(0f),
                    trimEndSec = (endInput.text?.toString()?.toFloatOrNull() ?: durSec).coerceAtLeast(1f)
                )
            }
            onConfirm(cfg)
        }
    }

    private fun openLocalCompressFlow(uri: Uri, knownName: String?) {
        val info = probeVideoInfo(this, uri, knownName ?: "ReelGrab_video.mp4")
        val sizeStr = if (info.sizeBytes > 0) Formatter.formatShortFileSize(this, info.sizeBytes) else ""
        val subtitle = "${info.displayWidth}×${info.displayHeight} · ${formatDurationShort(info.durationMs)}" +
            if (sizeStr.isNotEmpty()) " · $sizeStr" else ""
        showCompressDialog(
            title = "Compress Video",
            subtitle = subtitle,
            initial = CompressConfig(preset = QualityPreset.BALANCED_720P),
            allowOriginal = false,
            actionLabel = "Compress"
        ) { cfg ->
            startLocalCompress(uri, info.displayName, cfg)
        }
    }

    private fun openLocalSplitFlow(uri: Uri, knownName: String?) {
        val info = probeVideoInfo(this, uri, knownName ?: "ReelGrab_video.mp4")
        showSplitDialog(info) { cfg ->
            startLocalSplit(uri, info.displayName, cfg)
        }
    }

    private fun startDownloadAndCompress(url: String, baseName: String, config: CompressConfig) {
        if (jobStage != null) return
        val cancel = AtomicBoolean(false)
        jobCancel = cancel
        jobStage = "Downloading"
        jobPercent = 0
        fill.level = 0
        setBanner("")
        render()

        thread(name = "ReelGrab-DLCompress") {
            try {
                val res = downloadAndCompress(applicationContext, url, baseName, config, cancel) { p, stage ->
                    ui.post {
                        jobStage = stage
                        jobPercent = p
                        ObjectAnimator.ofInt(fill, "level", p * 100).setDuration(180).start()
                        render()
                    }
                }
                ui.post {
                    finishJob()
                    animateListBatch = true
                    refresh()
                    val orig = Formatter.formatShortFileSize(this, res.origBytes)
                    val out = Formatter.formatShortFileSize(this, res.outBytes)
                    val msg = if (res.savedPct > 0) {
                        "Saved ${res.savedPct}% · $orig → $out"
                    } else {
                        "Saved compressed video · $out"
                    }
                    celebrate(msg)
                }
            } catch (_: InterruptedException) {
                ui.post { finishJob(); setBanner("Cancelled.", isError = false); render() }
            } catch (e: Exception) {
                ui.post { finishJob(); setBanner("Compression failed: ${e.message ?: "unsupported video format"}"); render() }
            }
        }
    }

    private fun startLocalCompress(sourceUri: Uri, sourceName: String, config: CompressConfig) {
        if (jobStage != null) return
        val cancel = AtomicBoolean(false)
        jobCancel = cancel
        jobStage = "Compressing"
        jobPercent = 0
        fill.level = 0
        setBanner("")
        render()

        val outName = "${sourceName.substringBeforeLast('.')}${config.suffix()}.mp4"
        thread(name = "ReelGrab-Compress") {
            try {
                val res = VideoCompressor.compressUri(applicationContext, sourceUri, outName, config, cancel) { p ->
                    ui.post {
                        jobPercent = p
                        ObjectAnimator.ofInt(fill, "level", p * 100).setDuration(180).start()
                        render()
                    }
                }
                ui.post {
                    finishJob()
                    animateListBatch = true
                    refresh()
                    val orig = Formatter.formatShortFileSize(this, res.origBytes)
                    val out = Formatter.formatShortFileSize(this, res.outBytes)
                    val msg = if (res.savedPct > 0) {
                        "Saved ${res.savedPct}% · $orig → $out"
                    } else {
                        "Compressed · $out"
                    }
                    celebrate(msg)
                }
            } catch (_: InterruptedException) {
                ui.post { finishJob(); setBanner("Compression cancelled.", isError = false); render() }
            } catch (e: Exception) {
                ui.post { finishJob(); setBanner("Compression failed: ${e.message ?: "unsupported video"}"); render() }
            }
        }
    }

    private fun startLocalSplit(sourceUri: Uri, sourceName: String, config: SplitConfig) {
        if (jobStage != null) return
        val cancel = AtomicBoolean(false)
        jobCancel = cancel
        jobStage = if (config.mode == SplitMode.TRIM_RANGE) "Trimming" else "Splitting"
        jobPercent = 0
        fill.level = 0
        setBanner("")
        render()

        thread(name = "ReelGrab-Split") {
            try {
                val parts = VideoSplitter.splitUri(applicationContext, sourceUri, sourceName, config, cancel) { p ->
                    ui.post {
                        jobPercent = p
                        ObjectAnimator.ofInt(fill, "level", p * 100).setDuration(180).start()
                        render()
                    }
                }
                ui.post {
                    finishJob()
                    animateListBatch = true
                    refresh()
                    val label = if (config.mode == SplitMode.TRIM_RANGE) {
                        "Trimmed clip saved ✓"
                    } else {
                        "Split into ${parts.size} lossless parts ✓"
                    }
                    celebrate(label)
                }
            } catch (_: InterruptedException) {
                ui.post { finishJob(); setBanner("Splitting cancelled.", isError = false); render() }
            } catch (e: Exception) {
                ui.post { finishJob(); setBanner("Split failed: ${e.message ?: "could not split video"}"); render() }
            }
        }
    }

    private fun runLocalAudioExtract(sourceUri: Uri, knownName: String?) {
        if (jobStage != null) return
        val info = probeVideoInfo(this, sourceUri, knownName ?: "ReelGrab_audio.mp4")
        val outName = "${info.displayName.substringBeforeLast('.')}.m4a"
        val cancel = AtomicBoolean(false)
        jobCancel = cancel
        jobStage = "Extracting audio"
        jobPercent = 0
        fill.level = 0
        setBanner("")
        render()

        thread(name = "ReelGrab-LocalAudio") {
            try {
                extractAudioFromUri(applicationContext, sourceUri, outName, cancel) { p ->
                    ui.post {
                        jobPercent = p
                        ObjectAnimator.ofInt(fill, "level", p * 100).setDuration(180).start()
                        render()
                    }
                }
                ui.post {
                    finishJob()
                    animateListBatch = true
                    refresh()
                    celebrate("Lossless audio saved ✓")
                }
            } catch (_: InterruptedException) {
                ui.post { finishJob(); setBanner("Audio extraction cancelled.", isError = false); render() }
            } catch (e: Exception) {
                ui.post { finishJob(); setBanner("Audio extraction failed: ${e.message ?: "no audio track"}"); render() }
            }
        }
    }

    private fun finishJob() {
        jobStage = null
        jobPercent = 0
        jobCancel = null
        fill.level = 0
    }

    private fun sheet(title: String, labels: List<String>, subtitle: String? = null, pick: (Int) -> Unit) {
        try {
            SurfaceKit.showActionSheet(this, title, subtitle, labels, pick)
        } catch (_: Exception) {}
    }

    private fun history() {
        val links = Library.read(this, "links")
        if (links.isEmpty()) {
            setBanner("No link history yet.", isError = false)
            return
        }
        val labels = links.map { "@${it.optString("user")} · ${it.optString("id")}  (${ago(it.optLong("time"))})" }
        sheet("Recent links", labels + "Clear link history") { i ->
            if (i == links.size) {
                Library.clear(this, "links")
                Toast.makeText(this, "History cleared", Toast.LENGTH_SHORT).show()
            } else {
                input.setText("https://www.instagram.com/p/${links[i].optString("id")}/")
            }
        }
    }

    private fun shared(i: Intent?) {
        i?.getStringExtra(Intent.EXTRA_TEXT)?.let {
            if (shortcode(it) != null) input.setText(it)
        }
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        shared(i)
    }

    private fun enqueue(url: String, name: String) {
        val dm = manager
        if (dm == null) {
            setBanner("Download Manager is unavailable on this device.")
            return
        }
        try {
            watching = dm.enqueue(
                DownloadManager.Request(Uri.parse(url))
                    .setTitle(name)
                    .setMimeType(mime(name))
                    .addRequestHeader("User-Agent", UA)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "ReelGrab/$name")
            )
            percent = 0
            fill.level = 0
            render()
            ui.removeCallbacks(poll)
            ui.post(poll)
        } catch (e: Exception) {
            setBanner("Could not start download: ${e.message ?: "check storage permissions"}")
        }
    }

    private fun audio(url: String, name: String) {
        if (jobStage != null) return
        val cancel = AtomicBoolean(false)
        jobCancel = cancel
        jobStage = "Extracting audio"
        jobPercent = 0
        fill.level = 0
        setBanner("")
        render()
        thread(name = "ReelGrab-Audio") {
            val err = try {
                saveAudio(applicationContext, url, name, cancel) { p ->
                    ui.post {
                        jobPercent = p
                        ObjectAnimator.ofInt(fill, "level", p * 100).setDuration(180).start()
                        render()
                    }
                }
                null
            } catch (e: Exception) {
                e.message ?: "Couldn't extract audio."
            }
            ui.post {
                finishJob()
                if (err == null) {
                    animateListBatch = true
                    refresh()
                    celebrate("Lossless audio saved ✓")
                } else {
                    if (cancel.get()) setBanner("Cancelled.", isError = false) else setBanner("Audio extraction failed: $err")
                    render()
                }
            }
        }
    }

    private fun render() {
        val isClear = input.length() > 0
        if (isClear != lastPasteIsClear) {
            lastPasteIsClear = isClear
            paste.text = if (isClear) "Clear" else "Paste"
            Motion.microPop(paste)
        }
        if (celebrating) return
        val activeDm = watching != -1L
        val activeJob = jobStage != null
        val busy = activeDm || activeJob
        button.background = if (busy) filling else solidPrimary
        button.setTextColor(if (busy) Palette.ON_PRIMARY_CONTAINER else Palette.ON_PRIMARY)
        button.text = when {
            activeJob -> "$jobStage $jobPercent% · Cancel"
            activeDm -> if (waiting) "Waiting for network · Cancel" else "Downloading $percent% · Cancel"
            wanted != null || (loading && current() != null) -> "Finding media…"
            downloadConfig.preset != QualityPreset.ORIGINAL && current() != null -> "Download · ${downloadConfig.pillLabel()}"
            else -> "Download"
        }
        button.isEnabled = busy || (wanted == null && current() != null)
        if (wanted != null || (loading && current() != null)) {
            if (!pulse.isStarted) pulse.start()
        } else {
            pulse.cancel()
            button.alpha = if (button.isEnabled) 1f else 0.38f
        }
    }

    private fun celebrate(label: String = "Saved to Downloads/ReelGrab ✓") {
        celebrating = true
        button.apply {
            background = solidSuccess
            setTextColor(Palette.SURFACE)
            text = label
            alpha = 1f
            isEnabled = false
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            scaleX = 0.93f
            scaleY = 0.93f
            animate()
                .scaleX(1f)
                .scaleY(1f)
                .setInterpolator(Motion.popSpring)
                .setDuration(420L)
                .start()
        }
        if (visibleItems.isNotEmpty()) list.smoothScrollToPosition(0)
        ui.postDelayed({ celebrating = false; render() }, 2100)
    }

    /** Null-safe, crash-proof DownloadManager + Library refresh. */
    private fun refresh() {
        val done = ArrayList<Item>()
        var stillThere = false
        var finished = false
        try {
            manager?.query(DownloadManager.Query())?.use { c ->
                fun safeLong(col: String): Long {
                    val idx = c.getColumnIndex(col)
                    return if (idx >= 0) c.getLong(idx) else 0L
                }
                fun safeString(col: String): String {
                    val idx = c.getColumnIndex(col)
                    return if (idx >= 0) c.getString(idx).orEmpty() else ""
                }
                while (c.moveToNext()) {
                    val id = safeLong(DownloadManager.COLUMN_ID)
                    val total = safeLong(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                    val status = safeLong(DownloadManager.COLUMN_STATUS).toInt()
                    when (status) {
                        DownloadManager.STATUS_SUCCESSFUL -> {
                            val title = safeString(DownloadManager.COLUMN_TITLE).ifBlank { "ReelGrab_$id.mp4" }
                            val modified = safeLong(DownloadManager.COLUMN_LAST_MODIFIED_TIMESTAMP)
                            done.add(Item(id, title, total.coerceAtLeast(0L), modified))
                            if (id == watching) finished = true
                        }
                        DownloadManager.STATUS_FAILED -> {
                            try { manager?.remove(id) } catch (_: Exception) {}
                            found.clear()
                            if (id == watching) setBanner("Download failed. Check your connection and storage.")
                        }
                        else -> {
                            if (watching == -1L) watching = id
                            if (id == watching) {
                                stillThere = true
                                waiting = status == DownloadManager.STATUS_PAUSED
                                val soFar = safeLong(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                                percent = if (total > 0) ((soFar * 100) / total).toInt().coerceIn(0, 100) else 0
                                ObjectAnimator.ofInt(fill, "level", percent * 100).setDuration(260).start()
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        if (!stillThere) watching = -1L

        val seenUris = HashSet<String>()
        listOf("media", "audio").forEach { key ->
            Library.read(this, key).forEach {
                val u = it.optString("id")
                if (u.isNotEmpty() && seenUris.add(u)) {
                    done.add(
                        Item(
                            -(u.hashCode() and 0x7fffffff).toLong() - 2,
                            it.optString("name").ifBlank { if (key == "audio") "ReelGrab_audio.m4a" else "ReelGrab_video.mp4" },
                            it.optLong("size").coerceAtLeast(0L),
                            it.optLong("time"),
                            u
                        )
                    )
                }
            }
        }
        done.sortByDescending { it.time }
        val changed = !listLoaded || allItems != done
        listLoaded = true
        allItems.clear()
        allItems.addAll(done)

        val totalBytes = allItems.sumOf { it.size }
        statsChip.text = if (allItems.isEmpty()) {
            "Fast saver · Compressor · Splitter"
        } else {
            "${allItems.size} saved · ${Formatter.formatShortFileSize(this, totalBytes)}"
        }

        if (changed) applyFilters()
        if (finished) celebrate() else render()
    }

    private fun applyFilters() {
        val counts = mapOf(
            "all" to allItems.size,
            "video" to allItems.count { it.kind == "video" },
            "audio" to allItems.count { it.kind == "audio" },
            "photo" to allItems.count { it.kind == "photo" }
        )
        val labels = mapOf("all" to "All", "video" to "Videos", "audio" to "Audio", "photo" to "Photos")
        filterChips.forEach { (key, tv) ->
            val selected = key == activeFilter
            val count = counts[key] ?: 0
            tv.text = if (count > 0) "${labels[key]} $count" else labels[key]
            tv.setTextColor(if (selected) Palette.ON_SECONDARY_CONTAINER else Palette.ON_SURFACE_VARIANT)
            // M3 Expressive shape morph: active chip morphs from pill (999dp) to rounded-rect (12dp)
            tv.background = if (selected) {
                SurfaceKit.roundRect(this, Palette.SECONDARY_CONTAINER, 12)
            } else {
                SurfaceKit.roundRect(this, Palette.SURFACE_LOWEST, 999, Palette.OUTLINE_VARIANT)
            }
        }

        visibleItems.clear()
        allItems.forEach { item ->
            val matchesFilter = activeFilter == "all" || item.kind == activeFilter
            val matchesSearch = searchQuery.isEmpty() ||
                item.name.lowercase().contains(searchQuery) ||
                displayTitle(item.name).lowercase().contains(searchQuery)
            if (matchesFilter && matchesSearch) visibleItems.add(item)
        }
        adapter.notifyDataSetChanged()
        if (animateListBatch) {
            ui.post { animateListBatch = false }
        }

        val hasAny = allItems.isNotEmpty()
        recentHeader.visibility = if (hasAny) View.VISIBLE else View.GONE
        filterScroll.visibility = if (hasAny) View.VISIBLE else View.GONE
        empty.visibility = if (visibleItems.isEmpty()) View.VISIBLE else View.GONE
        list.visibility = if (visibleItems.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun row(item: Item, old: View?, position: Int): View {
        val view = (old as? LinearLayout) ?: line().apply {
            background = SurfaceKit.listRow(this@MainActivity)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(11), dp(8), dp(11))

            val thumbBox = FrameLayout(context).apply {
                addView(ImageView(context).apply {
                    background = SurfaceKit.roundRect(context, Palette.SURFACE_CONTAINER, 13)
                    clipToOutline = true
                    scaleType = ImageView.ScaleType.CENTER_CROP
                }, FrameLayout.LayoutParams(dp(52), dp(72)))
                addView(text("♪", 22f, Palette.PRIMARY).apply {
                    gravity = Gravity.CENTER
                    visibility = View.GONE
                }, FrameLayout.LayoutParams(dp(52), dp(72)))
            }
            addView(thumbBox, LinearLayout.LayoutParams(dp(52), dp(72)))

            addView(column().apply {
                setPadding(dp(14), 0, dp(6), 0)
                addView(text("", 15f, Palette.ON_SURFACE).apply {
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setSingleLine()
                    ellipsize = TextUtils.TruncateAt.END
                })
                addView(text("", 12f, Palette.ON_SURFACE_VARIANT).apply {
                    fontFeatureSettings = "tnum"
                    setSingleLine()
                }, margin(-2, 3))
            }, LinearLayout.LayoutParams(0, -2, 1f))

            addView(text("⋮", 20f, Palette.ON_SURFACE_VARIANT).apply {
                contentDescription = "More actions"
                gravity = Gravity.CENTER
                minWidth = dp(44)
                minHeight = dp(44)
            })
        }

        view.translationX = 0f
        if (animateListBatch && position < 7) {
            Motion.glideIn(view, delayMs = position * 30L, offsetDp = 12f, durationMs = 340L)
        }

        val thumbBox = view.getChildAt(0) as FrameLayout
        val img = thumbBox.getChildAt(0) as ImageView
        val audioGlyph = thumbBox.getChildAt(1) as TextView
        val labels = view.getChildAt(1) as LinearLayout
        val moreBtn = view.getChildAt(2) as TextView

        (labels.getChildAt(0) as TextView).text = displayTitle(item.name)
        val ext = item.name.substringAfterLast('.', "MP4").uppercase()
        (labels.getChildAt(1) as TextView).text =
            "${Formatter.formatShortFileSize(this, item.size)} · $ext · ${ago(item.time)}"

        if (item.kind == "audio") {
            img.setImageBitmap(null)
            img.background = SurfaceKit.roundRect(this, Palette.PRIMARY_CONTAINER, 13)
            audioGlyph.visibility = View.VISIBLE
        } else {
            img.background = SurfaceKit.roundRect(this, Palette.SURFACE_CONTAINER, 13)
            audioGlyph.visibility = View.GONE
            val cached = thumbCache.get(item.id)
            img.setImageBitmap(cached)
            if (cached == null) thumbnail(item)
        }

        moreBtn.setOnClickListener { menu(item) }

        var startX = 0f
        var startY = 0f
        view.setOnTouchListener { v, e ->
            val dx = e.rawX - startX
            val still = abs(dx) < dp(10) && abs(e.rawY - startY) < dp(10)
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = e.rawX; startY = e.rawY
                    v.animate().scaleX(0.98f).scaleY(0.98f).alpha(0.84f).setDuration(90).start()
                }
                MotionEvent.ACTION_MOVE -> if (abs(dx) > dp(16)) {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    v.translationX = dx
                }
                else -> {
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .alpha(1f)
                        .translationX(0f)
                        .setDuration(280)
                        .setInterpolator(Motion.spatialSpring)
                        .start()
                    if (e.action == MotionEvent.ACTION_UP) {
                        if (abs(dx) > v.width / 3) act(item, "Delete")
                        else if (still && e.eventTime - e.downTime > 450) menu(item)
                        else if (still) act(item, "Play")
                    }
                }
            }
            true
        }
        return view
    }

    private fun menu(item: Item) {
        val actions = if (item.kind == "video") {
            listOf(
                "Play / View",
                "Compress video",
                "Split / Trim video",
                "Extract audio (Lossless M4A)",
                "Share",
                "Open with",
                "Delete"
            )
        } else {
            listOf("Play / View", "Share", "Open with", "Delete")
        }
        sheet(displayTitle(item.name), actions) { i ->
            val picked = actions[i]
            when (picked) {
                "Play / View" -> act(item, "Play")
                "Compress video" -> {
                    val uri = fileUri(item)
                    if (uri == null) setBanner("That video is no longer on your device.")
                    else openLocalCompressFlow(uri, item.name)
                }
                "Split / Trim video" -> {
                    val uri = fileUri(item)
                    if (uri == null) setBanner("That video is no longer on your device.")
                    else openLocalSplitFlow(uri, item.name)
                }
                "Extract audio (Lossless M4A)" -> {
                    val uri = fileUri(item)
                    if (uri == null) setBanner("That video is no longer on your device.")
                    else runLocalAudioExtract(uri, item.name)
                }
                else -> act(item, picked)
            }
        }
    }

    private fun fileUri(item: Item): Uri? = try {
        if (item.uri != null) Uri.parse(item.uri) else manager?.getUriForDownloadedFile(item.id)
    } catch (_: Exception) {
        null
    }

    private fun act(item: Item, action: String) {
        if (action == "Delete") {
            AlertDialog.Builder(this)
                .setTitle("Delete file?")
                .setMessage("Remove ${displayTitle(item.name)} from your device?")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete") { _, _ ->
                    if (item.uri == null) {
                        try { manager?.remove(item.id) } catch (_: Exception) {}
                    } else {
                        try { contentResolver.delete(Uri.parse(item.uri), null, null) } catch (_: Exception) {}
                        Library.remove(this, "audio", item.uri)
                        Library.remove(this, "media", item.uri)
                    }
                    thumbCache.remove(item.id)
                    refresh()
                }.show()
            return
        }
        val uri = fileUri(item)
        if (uri == null) {
            setBanner("That file is no longer on your device.")
            return
        }
        val type = mime(item.name)
        val play = action == "Play" && !type.startsWith("image")
        val intent = when {
            play -> Intent(this, PlayerActivity::class.java)
                .setData(uri)
                .putExtra("title", displayTitle(item.name))
                .putExtra("audio", item.kind == "audio")
            action == "Share" -> Intent(Intent.ACTION_SEND)
                .setType(type)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .apply { clipData = ClipData.newRawUri("media", uri) }
            else -> Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        launch(if (play) intent else Intent.createChooser(intent, null))
    }

    private fun launch(i: Intent) {
        try {
            startActivity(i)
            @Suppress("DEPRECATION")
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        } catch (_: ActivityNotFoundException) {
            setBanner("No app on your device can open this.")
        } catch (_: Exception) {
            setBanner("Could not open this item.")
        }
    }

    private fun thumbnail(item: Item) {
        if (item.kind == "audio" || thumbPool.isShutdown) return
        if (!thumbLoading.add(item.id)) return
        thumbPool.execute {
            val retriever = MediaMetadataRetriever()
            try {
                val source = fileUri(item) ?: return@execute
                val frame: Bitmap? = if (item.kind == "photo") {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                    contentResolver.openInputStream(source)?.use { BitmapFactory.decodeStream(it, null, opts) }
                } else {
                    retriever.setDataSource(this, source)
                    retriever.getFrameAtTime(0)
                }
                if (frame != null) {
                    val small = ThumbnailUtils.extractThumbnail(frame, dp(52), dp(72))
                    if (small != null) {
                        thumbCache.put(item.id, small)
                        ui.post { adapter.notifyDataSetChanged() }
                    }
                }
            } catch (_: Exception) {
            } finally {
                thumbLoading.remove(item.id)
                try { retriever.release() } catch (_: Exception) {}
            }
        }
    }

    private fun copyText(text: String, toast: String) {
        try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            cm.setPrimaryClip(ClipData.newPlainText("ReelGrab", text))
            Toast.makeText(this, toast, Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {}
    }

    private fun fromClipboard(asked: Boolean) {
        try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = cm?.primaryClip
            val s = if (clip != null && clip.itemCount > 0) clip.getItemAt(0)?.coerceToText(this)?.toString() else null
            val code = shortcode(s)
            if (code != null && (asked || code != saved)) {
                input.setText(s)
            } else if (asked) {
                setBanner("Copy an Instagram reel or post link first.", isError = false)
            }
        } catch (_: Exception) {
            if (asked) setBanner("Could not read clipboard.", isError = false)
        }
    }

    override fun onWindowFocusChanged(focus: Boolean) {
        super.onWindowFocusChanged(focus)
        if (focus && input.length() == 0) fromClipboard(false)
    }

    override fun onResume() {
        super.onResume()
        ui.post(poll)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(poll)
        ui.removeCallbacks(debounceLookup)
    }

    override fun onDestroy() {
        super.onDestroy()
        activeExtractor?.cancel()
        jobCancel?.set(true)
        if (receiverRegistered) {
            try { unregisterReceiver(downloadReceiver) } catch (_: Exception) {}
            receiverRegistered = false
        }
        netPool.shutdownNow()
        thumbPool.shutdownNow()
    }

    override fun onSaveInstanceState(b: Bundle) {
        super.onSaveInstanceState(b)
        b.putLong("watching", watching)
        b.putString("filter", activeFilter)
    }

    private fun ago(time: Long) = if (time > 0) DateUtils.getRelativeTimeSpanString(time) else ""
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun line() = LinearLayout(this)
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun text(s: String, size: Float, color: Int) = TextView(this).apply { text = s; textSize = size; setTextColor(color) }
    private fun margin(height: Int, top: Int) = LinearLayout.LayoutParams(-1, height).apply { topMargin = dp(top) }

    private fun tonalPill(label: String, bg: Int, fg: Int, onClick: () -> Unit): TextView = text(label, 12.5f, fg).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(8), dp(14), dp(8))
        minHeight = dp(38)
        background = SurfaceKit.ripple(this@MainActivity, bg, 999)
        Motion.attachPressSpring(this, 0.955f)
        setOnClickListener { onClick() }
    }
}
