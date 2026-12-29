package com.reelgrab

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.LayoutTransition
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Material 3 Expressive Light Tokens — refined for calm, minimal Apple/OpenAI clarity
 * with generous whitespace, pure white elevated cards, and subtle tonal hierarchy.
 */
object Palette {
    private var dark = false
    fun init(ctx: Context) { dark = (ctx.resources.configuration.uiMode and 0x30) == 0x20 }
    private fun c(light: Long, night: Long) = (if (dark) night else light).toInt()
    val SURFACE get() = c(0xFFF8F9FA, 0xFF101418)
    val SURFACE_LOWEST get() = c(0xFFFFFFFF, 0xFF1A1F26)
    val SURFACE_LOW get() = c(0xFFF3F6FC, 0xFF181C22)
    val SURFACE_CONTAINER get() = c(0xFFEDF2FA, 0xFF22272F)
    val SURFACE_HIGH get() = c(0xFFE7EEF8, 0xFF2A3038)
    val SURFACE_HIGHEST get() = c(0xFFDFE7F4, 0xFF333A43)
    val ON_SURFACE get() = c(0xFF1F1F1F, 0xFFE3E3E3)
    val ON_SURFACE_VARIANT get() = c(0xFF444746, 0xFFC4C7C5)
    val OUTLINE get() = c(0xFF747775, 0xFF8E918F)
    val OUTLINE_VARIANT get() = c(0xFFE0E3E7, 0xFF333A43)
    val PRIMARY get() = c(0xFF0B57D0, 0xFFA8C7FA)
    val ON_PRIMARY get() = c(0xFFFFFFFF, 0xFF062E6F)
    val PRIMARY_CONTAINER get() = c(0xFFD3E3FD, 0xFF0842A0)
    val ON_PRIMARY_CONTAINER get() = c(0xFF041E49, 0xFFD3E3FD)
    val SECONDARY_CONTAINER get() = c(0xFFC2E7FF, 0xFF004A77)
    val ON_SECONDARY_CONTAINER get() = c(0xFF001D35, 0xFFC2E7FF)
    val TERTIARY get() = c(0xFF146C2E, 0xFF6DD58C)
    val TERTIARY_CONTAINER get() = c(0xFFC4EED0, 0xFF0F5223)
    val ON_TERTIARY_CONTAINER get() = c(0xFF072711, 0xFFC4EED0)
    val ERROR_CONTAINER get() = c(0xFFF9DEDC, 0xFF8C1D18)
    val ON_ERROR_CONTAINER get() = c(0xFF410E0B, 0xFFF9DEDC)
    val RIPPLE get() = c(0x1A0B57D0, 0x1FA8C7FA)
}

/**
 * Damped harmonic oscillator spring interpolator for organic, interruption-friendly physics.
 */
class SpringInterpolator(
    private val damping: Float = 0.78f,
    private val omega: Float = 17.0f
) : Interpolator {
    override fun getInterpolation(t: Float): Float {
        if (t <= 0f) return 0f
        if (t >= 1f) return 1f
        return if (damping >= 1f) {
            (1.0 - exp((-omega * t).toDouble()) * (1.0 + omega * t)).toFloat().coerceIn(0f, 1f)
        } else {
            val wd = omega * sqrt(1.0 - damping * damping)
            val decay = exp((-damping * omega * t).toDouble())
            val osc = cos(wd * t) + (damping / sqrt(1.0 - damping * damping)) * sin(wd * t)
            (1.0 - decay * osc).toFloat()
        }
    }
}

/**
 * Motion Choreography Engine:
 * Combines Material 3 Expressive springs with calm, minimal Apple/OpenAI deceleration curves.
 */
object Motion {
    /** Smooth, zero-overshoot editorial curve (Apple/OpenAI standard feel). */
    val smoothOut: Interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    /** Material 3 Emphasized decelerate curve for layout shifts and reveals. */
    val emphasizedDecel: Interpolator = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
    /** Material 3 Expressive spatial spring — subtle, refined bounce. */
    val spatialSpring: Interpolator = SpringInterpolator(0.74f, 17.5f)
    /** Playful celebration / micro-pop spring. */
    val popSpring: Interpolator = SpringInterpolator(0.64f, 16.5f)
    /** Critically damped fast effects spring (opacity / press down). */
    val crispEffects: Interpolator = SpringInterpolator(1.0f, 24.0f)

    /** Configures smooth, non-jarring automatic container transitions when views show/hide/resize. */
    fun smoothLayoutTransition(): LayoutTransition = LayoutTransition().apply {
        enableTransitionType(LayoutTransition.CHANGING)
        enableTransitionType(LayoutTransition.APPEARING)
        enableTransitionType(LayoutTransition.DISAPPEARING)
        enableTransitionType(LayoutTransition.CHANGE_APPEARING)
        enableTransitionType(LayoutTransition.CHANGE_DISAPPEARING)
        setDuration(LayoutTransition.CHANGING, 300L)
        setDuration(LayoutTransition.CHANGE_APPEARING, 300L)
        setDuration(LayoutTransition.CHANGE_DISAPPEARING, 260L)
        setDuration(LayoutTransition.APPEARING, 280L)
        setDuration(LayoutTransition.DISAPPEARING, 180L)
        setInterpolator(LayoutTransition.CHANGING, emphasizedDecel)
        setInterpolator(LayoutTransition.CHANGE_APPEARING, emphasizedDecel)
        setInterpolator(LayoutTransition.CHANGE_DISAPPEARING, emphasizedDecel)
        setInterpolator(LayoutTransition.APPEARING, smoothOut)
        setInterpolator(LayoutTransition.DISAPPEARING, crispEffects)
    }

    /** Tactile spring press scale (Apple/M3 Expressive feel). */
    fun attachPressSpring(view: View, pressScale: Float = 0.965f) {
        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate()
                        .scaleX(pressScale)
                        .scaleY(pressScale)
                        .setDuration(95L)
                        .setInterpolator(crispEffects)
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(320L)
                        .setInterpolator(spatialSpring)
                        .start()
                }
            }
            false
        }
    }

    /** Choreographed upward glide + fade entrance (great for launch stagger & cards). */
    fun glideIn(view: View, delayMs: Long = 0L, offsetDp: Float = 14f, durationMs: Long = 420L) {
        val px = offsetDp * view.resources.displayMetrics.density
        view.animate().cancel()
        view.alpha = 0f
        view.translationY = px
        view.scaleX = 0.985f
        view.scaleY = 0.985f
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setStartDelay(delayMs)
            .setDuration(durationMs)
            .setInterpolator(smoothOut)
            .start()
    }

    /** Subtle scale-and-fade media/thumbnail reveal once bitmap finishes decoding. */
    fun revealImage(view: View) {
        view.animate().cancel()
        view.alpha = 0f
        view.scaleX = 0.94f
        view.scaleY = 0.94f
        view.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(340L)
            .setInterpolator(smoothOut)
            .start()
    }

    /** Subtle micro-pop when a chip or pill toggles state. */
    fun microPop(view: View) {
        view.animate().cancel()
        view.scaleX = 0.93f
        view.scaleY = 0.93f
        view.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(300L)
            .setInterpolator(popSpring)
            .start()
    }
}

/**
 * Pure Material 3 Expressive Light Component & Animated Sheet Factory.
 */
object SurfaceKit {
    fun dp(c: Context, v: Int): Int = (v * c.resources.displayMetrics.density).toInt()
    fun dpf(c: Context, v: Float): Float = v * c.resources.displayMetrics.density

    fun roundRect(c: Context, color: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dpf(c, radiusDp.toFloat())
            if (strokeColor != 0) setStroke(dp(c, strokeDp), strokeColor)
        }

    fun ripple(c: Context, color: Int, radiusDp: Int, strokeColor: Int = 0): Drawable =
        RippleDrawable(ColorStateList.valueOf(Palette.RIPPLE), roundRect(c, color, radiusDp, strokeColor), null)

    fun card(c: Context, radiusDp: Int = 22): Drawable =
        roundRect(c, Palette.SURFACE_LOWEST, radiusDp, Palette.OUTLINE_VARIANT, 1)

    fun listRow(c: Context): Drawable =
        roundRect(c, Palette.SURFACE_LOWEST, 18, Palette.OUTLINE_VARIANT, 1)

    fun primaryCta(c: Context, radiusDp: Int = 999): Drawable =
        ripple(c, Palette.PRIMARY, radiusDp)

    fun applySoftElevation(v: View, c: Context, dpVal: Int) {
        v.elevation = dpf(c, dpVal.toFloat())
        if (Build.VERSION.SDK_INT >= 28) {
            v.outlineAmbientShadowColor = 0x160F172A
            v.outlineSpotShadowColor = 0x1A0F172A
        }
    }

    /**
     * Minimal, calm M3 Expressive Bottom Sheet with choreographed row stagger
     * and smooth glide-down dismiss transition.
     */
    fun showActionSheet(
        activity: Activity,
        title: String,
        subtitle: String? = null,
        items: List<String>,
        onPick: (Int) -> Unit
    ) {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 20), dp(activity, 12), dp(activity, 20), dp(activity, 20))
            background = roundRect(activity, Palette.SURFACE_LOWEST, 28, Palette.OUTLINE_VARIANT, 1)
            applySoftElevation(this, activity, 6)
        }

        fun dismissAnimated(after: (() -> Unit)? = null) {
            shell.animate()
                .translationY(dpf(activity, 56f))
                .alpha(0f)
                .setDuration(180L)
                .setInterpolator(Motion.crispEffects)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        try { dialog.dismiss() } catch (_: Exception) {}
                        after?.invoke()
                    }
                })
                .start()
        }

        // Minimal drag handle
        shell.addView(View(activity).apply {
            background = roundRect(activity, Palette.OUTLINE_VARIANT, 999)
        }, LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(activity, 16)
        })

        // Title
        shell.addView(TextView(activity).apply {
            text = title
            textSize = 18.5f
            letterSpacing = -0.015f
            setTextColor(Palette.ON_SURFACE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(activity, 4), 0, dp(activity, 4), dp(activity, if (subtitle != null) 4 else 12))
        })

        if (!subtitle.isNullOrBlank()) {
            shell.addView(TextView(activity).apply {
                text = subtitle
                textSize = 13f
                setTextColor(Palette.ON_SURFACE_VARIANT)
                setPadding(dp(activity, 4), 0, dp(activity, 4), dp(activity, 14))
            })
        }

        val listCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        items.forEachIndexed { idx, label ->
            val isDestructive = label.startsWith("Delete", ignoreCase = true) || label.startsWith("Clear", ignoreCase = true)
            val row = TextView(activity).apply {
                text = label
                textSize = 15f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (isDestructive) Palette.ON_ERROR_CONTAINER else Palette.ON_SURFACE)
                setPadding(dp(activity, 16), dp(activity, 14), dp(activity, 16), dp(activity, 14))
                minHeight = dp(activity, 48)
                gravity = Gravity.CENTER_VERTICAL
                background = ripple(
                    activity,
                    if (isDestructive) Palette.ERROR_CONTAINER else Palette.SURFACE_LOW,
                    16
                )
                Motion.attachPressSpring(this, 0.975f)
                setOnClickListener { dismissAnimated { onPick(idx) } }
            }
            listCol.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(activity, 8)
            })
            // Subtle staggered glide for top rows
            if (idx < 6) {
                Motion.glideIn(row, delayMs = 40L + idx * 24L, offsetDp = 10f, durationMs = 320L)
            }
        }

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            addView(listCol)
        }
        shell.addView(scroll, LinearLayout.LayoutParams(-1, -2))

        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 14))
            addView(shell, LinearLayout.LayoutParams(-1, -2))
        }

        dialog.setContentView(outer)
        configureModalWindow(dialog)
        dialog.show()

        // Silky spring rise
        shell.translationY = dpf(activity, 72f)
        shell.alpha = 0f
        shell.scaleX = 0.97f
        shell.scaleY = 0.97f
        shell.animate()
            .translationY(0f)
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(380L)
            .setInterpolator(Motion.smoothOut)
            .start()
    }

    /** Minimal M3 Expressive Modal Dialog with smooth spring enter & glide exit. */
    fun showCustomModal(
        activity: Activity,
        title: String,
        content: View,
        positiveLabel: String,
        onPositive: () -> Unit
    ) {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 22), dp(activity, 16), dp(activity, 22), dp(activity, 20))
            background = roundRect(activity, Palette.SURFACE_LOWEST, 28, Palette.OUTLINE_VARIANT, 1)
            applySoftElevation(this, activity, 6)
        }

        fun dismissAnimated(after: (() -> Unit)? = null) {
            shell.animate()
                .translationY(dpf(activity, 52f))
                .alpha(0f)
                .setDuration(180L)
                .setInterpolator(Motion.crispEffects)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        try { dialog.dismiss() } catch (_: Exception) {}
                        after?.invoke()
                    }
                })
                .start()
        }

        shell.addView(View(activity).apply {
            background = roundRect(activity, Palette.OUTLINE_VARIANT, 999)
        }, LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(activity, 14)
        })

        shell.addView(TextView(activity).apply {
            text = title
            textSize = 20f
            letterSpacing = -0.015f
            setTextColor(Palette.ON_SURFACE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, 0, 0, dp(activity, 10))
        })

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            addView(content)
        }
        shell.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(activity, 16), 0, 0)
        }
        val cancelBtn = TextView(activity).apply {
            text = "Cancel"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Palette.ON_SURFACE_VARIANT)
            gravity = Gravity.CENTER
            setPadding(dp(activity, 18), dp(activity, 11), dp(activity, 18), dp(activity, 11))
            minHeight = dp(activity, 44)
            background = ripple(activity, Palette.SURFACE_CONTAINER, 999)
            Motion.attachPressSpring(this)
            setOnClickListener { dismissAnimated() }
        }
        val okBtn = TextView(activity).apply {
            text = positiveLabel
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Palette.ON_PRIMARY)
            gravity = Gravity.CENTER
            setPadding(dp(activity, 22), dp(activity, 11), dp(activity, 22), dp(activity, 11))
            minHeight = dp(activity, 44)
            background = primaryCta(activity)
            Motion.attachPressSpring(this)
            setOnClickListener { dismissAnimated { onPositive() } }
        }
        btnRow.addView(cancelBtn, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(activity, 10) })
        btnRow.addView(okBtn, LinearLayout.LayoutParams(-2, -2))
        shell.addView(btnRow)

        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 14), dp(activity, 24), dp(activity, 14), dp(activity, 14))
            addView(shell, LinearLayout.LayoutParams(-1, -2))
        }

        dialog.setContentView(outer)
        configureModalWindow(dialog)
        dialog.show()

        shell.translationY = dpf(activity, 68f)
        shell.alpha = 0f
        shell.scaleX = 0.97f
        shell.scaleY = 0.97f
        shell.animate()
            .translationY(0f)
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(380L)
            .setInterpolator(Motion.smoothOut)
            .start()
    }

    private fun configureModalWindow(dialog: Dialog) {
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            setDimAmount(0.32f)
        }
    }
}
