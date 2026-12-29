```kotlin
package com.ajit.dynamicisland.ui

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.app.ActivityOptions
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.format.DateFormat
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.animation.doOnEnd
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.ajit.dynamicisland.InboxActivity
import com.ajit.dynamicisland.MainActivity
import com.ajit.dynamicisland.R
import com.ajit.dynamicisland.core.ActionStyle
import com.ajit.dynamicisland.core.Colors
import com.ajit.dynamicisland.core.IdleInfo
import com.ajit.dynamicisland.core.IslandAction
import com.ajit.dynamicisland.core.IslandActivity
import com.ajit.dynamicisland.core.IslandDebug
import com.ajit.dynamicisland.core.IslandRepository
import com.ajit.dynamicisland.core.IslandStack
import com.ajit.dynamicisland.core.IslandTools
import com.ajit.dynamicisland.core.Kind
import com.ajit.dynamicisland.core.NotificationParser
import com.ajit.dynamicisland.core.Prefs
import com.ajit.dynamicisland.core.ai.AiGate
import com.ajit.dynamicisland.core.ai.CatchUp
import com.ajit.dynamicisland.core.ai.SmartInbox
import com.ajit.dynamicisland.core.inbox.InboxEntry
import com.ajit.dynamicisland.core.inbox.InboxStore
import com.ajit.dynamicisland.core.modules.ModuleRegistry
import com.ajit.dynamicisland.core.tools.ToolCatalog
import com.ajit.dynamicisland.core.tools.ToolLayout
import com.ajit.dynamicisland.sdk.ai.AiClient
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The Dynamic Island overlay window controller.
 *
 * Draws a morphing pill around the punch-hole camera cutout with three active visual states:
 * - IDLE: either a dot concentric with the camera lens, or an optional info pill.
 * - COMPACT: icon/artwork + concise label beside the camera hole (+ optional satellite bubble).
 * - EXPANDED: full interactive card centered near the top of the screen.
 *
 * Specially tuned for top-left punch-hole devices (e.g. Samsung Galaxy A21s SM-A217F) so the
 * idle dot stays dead-center over the lens, the compact pill wraps concentrically around the
 * lens and expands strictly rightward, and expanded cards stay symmetrically centered.
 */
class IslandOverlay(
    base: Context,
    private val prefs: Prefs,
    private val globalAction: (Int) -> Boolean,
) : ContentBinder.Host {

    enum class Mode { HIDDEN, IDLE, COMPACT, EXPANDED }

    private data class Geo(
        val screenW: Int,
        val screenH: Int,
        val cx: Int,
        val top: Int,
        val idleW: Int,
        val idleH: Int,
        val camGap: Int,
        val expandedW: Int,
        val compactH: Int,
        val compactW: Int,
        val isLeftCutout: Boolean,
        val leftAnchorX: Int,
    )

    companion object {
        const val TOOLS_ID = "__tools"
        const val DIGEST_ID = "sys:digest"
        const val REPLY_LABEL = "Suggest replies"
        const val INBOX_ID = "__inbox"
        const val STACK_ID = "__stack"

        private const val COLLAPSE_TIMEOUT_MS = 15_000L
        private const val TICK_INTERVAL_MS = 500L
        private const val UNREAD_CACHE_MS = 20_000L
        private const val MIN_FLING_VELOCITY = 100f

        fun isPanel(id: String?) = id == TOOLS_ID || id == INBOX_ID || id == STACK_ID
    }

    private val ctx: Context = ContextThemeWrapper(base, R.style.Theme_Island_Overlay)
    private val wm = base.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val binder = ContentBinder(ctx, this)

    private fun dp(v: Int): Int = ctx.dp(v)
    private fun dp(v: Float): Int = ctx.dp(v)

    // ------------------------------------------------------------------ views

    private val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        clipChildren = false
        clipToPadding = false
    }
    private val leftSpacer = View(ctx)
    private val pillBg = GradientDrawable().apply { setColor(Color.BLACK) }
    private val pill = FrameLayout(ctx).apply {
        background = pillBg
        clipToOutline = true
        contentDescription = "Left Dynamic Island"
    }
    private val compactRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val compactLeft = FrameLayout(ctx)
    private val compactGap = View(ctx)
    private val compactRight = FrameLayout(ctx)
    private val expandedHost = FrameLayout(ctx)
    private val privacyDot = View(ctx)

    private val bubble = FrameLayout(ctx).apply {
        clipChildren = false
        clipToPadding = false
        isLongClickable = true
    }
    private val bubbleCircle = FrameLayout(ctx).apply {
        background = circle(Color.BLACK)
        clipToOutline = true
    }
    private val bubbleBadge = TextView(ctx).apply {
        setTextColor(Color.WHITE)
        textSize = 9.5f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        includeFontPadding = false
        background = GradientDrawable().apply {
            setColor(0xFF0A84FF.toInt())
            cornerRadius = 999f
            setStroke(dp(1.5f), Color.BLACK)
        }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isVisible = false
    }

    // Visual overlay window (non-touchable when separate touchView is attached)
    private val params = WindowManager.LayoutParams(
        1,
        1,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        title = "DynamicIsland"
        softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
    }

    // Dedicated touch target window so gestures stay tight around the pill bounds
    private val touchView = View(ctx).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
    private val touchParams = WindowManager.LayoutParams(
        1,
        1,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        title = "DynamicIslandTouch"
    }

    // ------------------------------------------------------------------ state

    private var attached = false
    private var touchAttached = false
    private var builtLeftCutout: Boolean? = null
    private var drawApplied = ""
    private var touchApplied = ""
    private val rootLoc = IntArray(2)
    private lateinit var geo: Geo

    private var mode = Mode.HIDDEN
    private var isIdleDot = false
    private var lastKey = ""
    private var lastSig = ""
    private var idleKey = ""

    private var curW = 0
    private var curH = 0
    private var curR = 0f
    private var bubbleW = 0
    private var animator: ValueAnimator? = null

    private var expandedId: String? = null
    private var stickyPeekId: String? = null
    private var preferredId: String? = null
    private var toolsPage = 0

    @Volatile private var inboxCache: List<InboxEntry> = emptyList()
    @Volatile private var inboxUnread = 0
    private var unreadAt = 0L

    private val dismissed = HashMap<String, Int>()
    private var foregroundPkg: String? = null
    private var statusBarHidden = false
    private var seenStatusBar = false

    private var input: ContentBinder.InputState? = null
    private var inputFor: String? = null

    private var primary: IslandActivity? = null
    private var secondary: IslandActivity? = null
    private var stack: IslandStack<IslandActivity> = IslandStack(null, null, 0, emptyList())
    private var previousIds: Set<String> = emptySet()

    private val tickers = mutableListOf<() -> Unit>()
    private val collapseRunnable = Runnable { if (input == null) collapse() }
    private val tickRunnable = object : Runnable {
        override fun run() {
            tickers.forEach { it() }
            handler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    private var digestShown = false
    private val digestListener = CatchUp.Listener { st -> if (digestShown) renderDigest(st) }
    private var ai: AiClient? = null

    // ------------------------------------------------------------------ lifecycle

    fun attach() {
        if (attached) return
        geo = computeGeo()
        layoutCompactRow(geo.isLeftCutout, geo.camGap)

        pill.addView(compactRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        pill.addView(expandedHost, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        privacyDot.background = circle(Color.GREEN)
        pill.addView(
            privacyDot,
            FrameLayout.LayoutParams(dp(7), dp(7), Gravity.END or Gravity.CENTER_VERTICAL).apply {
                marginEnd = dp(10)
            },
        )

        root.addView(leftSpacer, LinearLayout.LayoutParams(0, 1))
        root.addView(pill, LinearLayout.LayoutParams(geo.idleW, geo.idleH))

        bubble.addView(bubbleCircle, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        bubble.addView(bubbleBadge, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(14), Gravity.TOP or Gravity.END))
        root.addView(
            bubble,
            LinearLayout.LayoutParams(geo.compactH, geo.compactH).apply {
                marginStart = dp(6)
            },
        )
        bubble.isVisible = false
        expandedHost.isVisible = false

        val detector = GestureDetector(ctx, gestures)
        pill.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN && mode == Mode.EXPANDED) {
                rescheduleCollapse()
            }
            detector.onTouchEvent(e)
            true
        }
        bubble.setOnClickListener {
            secondary?.let {
                preferredId = it.id
                haptic()
                refresh()
            }
        }
        bubble.setOnLongClickListener {
            if (stack.count > 1) {
                haptic()
                expand(STACK_ID)
            }
            true
        }
        touchView.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                if (mode == Mode.EXPANDED && input == null) collapse()
                return@setOnTouchListener false
            }
            forward(e, hover = false)
            true
        }
        touchView.setOnHoverListener { _, e -> forward(e, hover = true) }

        root.setOnApplyWindowInsetsListener { v, insets ->
            val sbVisible = insets.isVisible(WindowInsets.Type.statusBars())
            if (sbVisible) seenStatusBar = true
            val hidden = seenStatusBar && !sbVisible
            IslandDebug.statusBarReported = if (sbVisible) "visible" else "hidden"
            if (hidden != statusBarHidden) {
                statusBarHidden = hidden
                handler.post { refresh() }
            }
            v.onApplyWindowInsets(insets)
        }

        curW = geo.idleW
        curH = geo.idleH
        curR = geo.idleH / 2f
        applyPill(curW, curH, curR)

        try {
            wm.addView(root, params)
            attached = true
            IslandDebug.overlayAttached = "yes"
        } catch (e: Exception) {
            IslandDebug.overlayAttached = "FAILED: ${e.javaClass.simpleName}: ${e.message}"
            return
        }

        try {
            wm.addView(touchView, touchParams)
            touchAttached = true
        } catch (e: Exception) {
            IslandDebug.overlayAttached = "yes (touch window FAILED: ${e.javaClass.simpleName}: ${e.message})"
            root.setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE && mode == Mode.EXPANDED && input == null) {
                    collapse()
                }
                false
            }
            params.flags = params.flags or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        }

        setWindow(curW, curH)
        refresh()
    }

    /**
     * Arranges [compactRow] children according to cutout side.
     * - Left cutout: [camera gap] -> [icon/artwork] -> [label/controls]
     * - Center cutout: [left slot] -> [camera gap] -> [right slot]
     */
    private fun layoutCompactRow(leftCutout: Boolean, camGap: Int) {
        if (builtLeftCutout == leftCutout) {
            (compactGap.layoutParams as? LinearLayout.LayoutParams)?.let {
                if (it.width != camGap) {
                    it.width = camGap
                    compactGap.requestLayout()
                }
            }
            return
        }
        compactRow.removeAllViews()
        if (leftCutout) {
            compactRow.addView(compactGap, LinearLayout.LayoutParams(camGap, 1))
            compactRow.addView(compactLeft, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
            compactRow.addView(compactRight, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        } else {
            compactRow.addView(compactLeft, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            compactRow.addView(compactGap, LinearLayout.LayoutParams(camGap, 1))
            compactRow.addView(compactRight, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        builtLeftCutout = leftCutout
    }

    fun detach() {
        handler.removeCallbacksAndMessages(null)
        animator?.cancel()
        pill.animate().cancel()
        compactRow.animate().cancel()
        expandedHost.animate().cancel()
        if (digestShown) {
            digestShown = false
            CatchUp.removeListener(digestListener)
        }
        if (input != null) {
            endInput()
        }
        if (touchAttached) try { wm.removeView(touchView) } catch (_: Exception) {}
        if (attached) try { wm.removeView(root) } catch (_: Exception) {}
        attached = false
        touchAttached = false
        drawApplied = ""
        touchApplied = ""
    }

    fun onSettingsChanged() {
        if (!attached) return
        geo = computeGeo()
        layoutCompactRow(geo.isLeftCutout, geo.camGap)
        lastKey = ""
        lastSig = ""
        idleKey = ""
        refresh()
    }

    fun setForeground(pkg: String) {
        if (pkg == foregroundPkg) return
        foregroundPkg = pkg
        IslandDebug.foreground = pkg
        refresh()
    }

    // ------------------------------------------------------------------ geometry

    private fun statusBarHeight(): Int {
        val id = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
        val h = if (id > 0) ctx.resources.getDimensionPixelSize(id) else 0
        return if (h in dp(16)..dp(64)) h else dp(28)
    }

    private fun computeGeo(): Geo {
        val bounds = wm.maximumWindowMetrics.bounds
        val sw = bounds.width()
        val sh = bounds.height()
        val sbH = statusBarHeight()
        val display = ctx.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
        val cut = try {
            display?.cutout?.boundingRects
                ?.filter { it.top < sbH && it.width() in 1 until (sw / 4) && it.height() in 1..(sbH * 2) }
                ?.minByOrNull { abs(it.centerX() - sw / 2) }
        } catch (_: Exception) {
            null
        }

        val maxCam = (sbH * 0.6f).roundToInt()
        val camD = (cut?.let { minOf(it.width(), it.height()) }?.takeIf { it >= dp(5) } ?: (sbH * 0.5f).roundToInt())
            .coerceAtMost(maxCam)
        val cx = cut?.centerX() ?: (sw / 2)
        val camCy = if (cut != null && cut.height() <= cut.width() * 1.3f) {
            cut.centerY()
        } else {
            cut?.let { it.top + camD / 2 } ?: (sbH / 2)
        }

        val idle = (camD + prefs.holeAdjust).coerceAtLeast(dp(4))
        val baseH = (camD + dp(10)).coerceIn(dp(20), (sbH * 0.95f).roundToInt().coerceAtLeast(dp(20)))
        val compactH = (baseH * prefs.heightScale).roundToInt().coerceAtLeast(idle + dp(2))

        val isLeftCutout = cut != null && cut.left < (sw / 4)
        // Align left-cutout pill edge so the left semicircle sits concentrically over the lens center
        val leftAnchorX = if (isLeftCutout) (cx - compactH / 2).coerceAtLeast(0) else 0
        // Reserve the lens radius + margin inside compactGap so icons never overlap the camera hole
        val camGap = if (isLeftCutout) {
            ((cx - leftAnchorX) + (camD / 2) + dp(4)).coerceAtLeast(camD + dp(8))
        } else {
            camD + dp(10)
        }

        val minCompactW = if (isLeftCutout) camGap + dp(24) else camD + dp(14)
        val compactW = ((compactH * 2.6f) * prefs.widthScale).roundToInt().coerceAtLeast(minCompactW)
        val top = max(0, camCy - compactH / 2)

        IslandDebug.geometry = "statusBar=${sbH}px cutout=${cut?.toShortString() ?: "none"} left=$isLeftCutout cam=${camD}px idle=${idle}px anchor=${leftAnchorX}px compact=${compactW}x${compactH}px"

        val expandedW = when (prefs.popupWidth) {
            0 -> (sw * 0.84f).roundToInt()
            2 -> sw - dp(6)
            else -> sw - dp(16)
        }
        binder.expandedScale = if (prefs.popupLargeText) 1.18f else 1f

        return Geo(
            screenW = sw,
            screenH = sh,
            cx = cx,
            top = top,
            idleW = idle,
            idleH = idle,
            camGap = camGap,
            expandedW = expandedW,
            compactH = compactH,
            compactW = compactW,
            isLeftCutout = isLeftCutout,
            leftAnchorX = leftAnchorX,
        )
    }

    // ------------------------------------------------------------------ state machine

    private fun isVisible(a: IslandActivity): Boolean {
        if (!prefs.kindEnabled(a.kind)) return false
        dismissed[a.id]?.let {
            if (it == a.contentHash) return false else dismissed.remove(a.id)
        }
        if (prefs.hideForegroundApp &&
            a.kind != Kind.CALL &&
            a.kind != Kind.SYSTEM &&
            a.packageName != ctx.packageName &&
            a.packageName == foregroundPkg
        ) return false
        return true
    }

    private fun hiddenByEnvironment(): Boolean {
        val pm = ctx.getSystemService(PowerManager::class.java)
        if (pm?.isPowerSaveMode == true) {
            IslandDebug.hiddenReason = "power save mode"
            return true
        }
        val landscape = ctx.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (landscape && prefs.hideLandscape) {
            IslandDebug.hiddenReason = "landscape"
            return true
        }
        if (statusBarHidden && prefs.hideFullscreen && expandedId == null) {
            val hide = IslandRepository.activities.value.values.none { it.kind == Kind.CALL && isVisible(it) }
            IslandDebug.hiddenReason = if (hide) "full-screen app" else "-"
            return hide
        }
        IslandDebug.hiddenReason = "-"
        return false
    }

    fun refresh(force: Boolean = false) {
        if (!attached) return
        if (input != null && !force) return

        val visible = IslandRepository.activities.value.values
            .filter { isVisible(it) }
            .sortedWith(compareByDescending<IslandActivity> { it.priority }.thenByDescending { it.updatedAt }.thenBy { it.id })

        preferredId = IslandStack.keepPreferred(preferredId, visible, previousIds, { it.id }, { it.kind == Kind.CALL })
        previousIds = visible.mapTo(HashSet()) { it.id }
        stack = IslandStack.arrange(visible, preferredId) { it.id }
        primary = stack.primary
        secondary = stack.bubble
        if (expandedId == STACK_ID && stack.count < 2) expandedId = null

        stickyPeekId?.let { id ->
            val a = visible.firstOrNull { it.id == id }
            if (a == null || !a.peek) {
                stickyPeekId = null
                if (expandedId == id) expandedId = null
            }
        }

        val exp = expandedId
        val expActivity = if (exp != null && !isPanel(exp)) visible.firstOrNull { it.id == exp } else null
        if (exp != null && !isPanel(exp) && expActivity == null) expandedId = null

        val target = when {
            hiddenByEnvironment() -> Mode.HIDDEN
            isPanel(expandedId) -> Mode.EXPANDED
            expActivity != null -> Mode.EXPANDED
            primary != null -> Mode.COMPACT
            prefs.showIdle || prefs.calibrate -> Mode.IDLE
            else -> Mode.HIDDEN
        }
        render(target, if (target == Mode.EXPANDED) expActivity else primary)
    }

    private fun render(target: Mode, a: IslandActivity?) {
        val privacyNow = prefs.fPrivacyDots && (IslandRepository.cameraInUse.value || IslandRepository.micInUse.value)
        val sig = listOf(
            target,
            expandedId,
            inputFor,
            sigOf(a),
            sigOf(secondary),
            stack.hidden,
            privacyNow,
            IslandRepository.cameraInUse.value,
            if (target == Mode.EXPANDED && isPanel(expandedId)) System.nanoTime() else 0,
        ).joinToString("|")

        if (sig == lastSig && target != Mode.HIDDEN) return
        lastSig = sig

        val key = "$target:${a?.id}:$expandedId:$inputFor"
        val swap = key != lastKey
        lastKey = key
        mode = target
        IslandDebug.mode = "$target ${a?.kind ?: ""} ${a?.title ?: ""}".trim()
        tickers.clear()

        val g = geo
        privacyDot.background = circle(if (IslandRepository.cameraInUse.value) 0xFF30D158.toInt() else 0xFFFF9F0A.toInt())

        if (target == Mode.HIDDEN) {
            isIdleDot = false
            root.visibility = View.INVISIBLE
            setTouchable(false)
            setWindow(1, 1)
            stopTicking()
            return
        }

        root.visibility = View.VISIBLE
        setTouchable(true)
        pill.contentDescription = a?.let { "${it.title}. ${it.text ?: ""}" } ?: "Left Dynamic Island"

        when (target) {
            Mode.IDLE -> {
                if (prefs.idleStyle == IdleInfo.Style.INFO && !prefs.calibrate) {
                    isIdleDot = false
                    expandedHost.isVisible = false
                    compactRow.isVisible = true
                    privacyDot.isVisible = privacyNow
                    setBubble(null)
                    if (g.isLeftCutout) {
                        compactLeft.setPadding(0, 0, dp(6), 0)
                    } else {
                        compactLeft.setPadding((g.compactH * 0.32f).roundToInt(), 0, 0, 0)
                    }
                    compactRight.setPadding(0, 0, if (privacyNow) dp(22) else (g.compactH * 0.32f).roundToInt(), 0)
                    idleKey = ""
                    bindInfoPill()
                    tickers += { bindInfoPill() }
                    applyLook(null)
                    val extra = (g.compactH * 3.4f * prefs.widthScale).roundToInt()
                    val maxW = maxCompactWidth(g, reserveBubble = false)
                    animateTo((g.compactW + extra).coerceAtMost(maxW), g.compactH, pillRadius(g.compactH))
                    if (swap) fadeIn(compactRow)
                } else {
                    isIdleDot = !privacyNow
                    compactRow.isVisible = false
                    expandedHost.isVisible = false
                    privacyDot.isVisible = privacyNow
                    setBubble(null)
                    applyLook(null, idle = true)
                    if (privacyNow) {
                        animateTo(g.compactH * 2, g.compactH, pillRadius(g.compactH))
                    } else {
                        animateTo(g.idleW, g.idleH, g.idleH / 2f)
                    }
                }
            }
            Mode.COMPACT -> {
                val act = a ?: return
                isIdleDot = false
                expandedHost.isVisible = false
                compactRow.isVisible = true
                privacyDot.isVisible = privacyNow
                if (g.isLeftCutout) {
                    compactLeft.setPadding(0, 0, dp(6), 0)
                } else {
                    compactLeft.setPadding((g.compactH * 0.18f).roundToInt(), 0, 0, 0)
                }
                compactRight.setPadding(0, 0, if (privacyNow) dp(22) else dp(12), 0)
                binder.bindCompact(act, compactLeft, compactRight, (g.compactH * 0.74f).roundToInt())
                val wide = act.kind in setOf(Kind.MESSAGE, Kind.NOTE, Kind.NAVIGATION, Kind.GENERIC)
                val extra = (g.compactH * (if (wide) 5.2f else 3.2f) * prefs.widthScale).roundToInt()
                applyLook(act)
                setBubble(secondary)
                val maxW = maxCompactWidth(g, reserveBubble = secondary != null)
                animateTo((g.compactW + extra).coerceAtMost(maxW), g.compactH, pillRadius(g.compactH))
                if (swap) fadeIn(compactRow)
            }
            Mode.EXPANDED -> {
                isIdleDot = false
                compactRow.isVisible = false
                privacyDot.isVisible = false
                setBubble(null)
                expandedHost.isVisible = true
                expandedHost.removeAllViews()
                val topPad = g.compactH + dp(2)
                val content = when {
                    expandedId == TOOLS_ID -> {
                        val pages = ToolLayout.pages(prefs.tools, prefs.toolsPerPage)
                        if (pages.isEmpty()) {
                            collapse()
                            return
                        }
                        toolsPage = toolsPage.coerceIn(0, pages.size - 1)
                        binder.expanded {
                            buildTools(topPad, pages[toolsPage].mapNotNull { toolCell(it) }, toolsPage, pages.size, input)
                        }
                    }
                    expandedId == INBOX_ID -> {
                        binder.expanded { buildInbox(topPad, inboxCache, inboxUnread, isLocked()) }
                    }
                    expandedId == STACK_ID -> {
                        binder.expanded { buildStack(topPad, stack.all.take(IslandStack.LIST_MAX), stack.primary?.id, stack.count) }
                    }
                    a != null -> {
                        binder.expanded { buildExpanded(a, topPad, if (inputFor == a.id) input else null) }
                    }
                    else -> {
                        collapse()
                        return
                    }
                }
                expandedHost.addView(content)
                content.measure(
                    View.MeasureSpec.makeMeasureSpec(g.expandedW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(g.screenH / 2, View.MeasureSpec.AT_MOST),
                )
                applyLook(a)
                animateTo(g.expandedW, max(content.measuredHeight, g.compactH * 2), dp(8) + dp(26) * prefs.roundness)
                if (swap) fadeIn(expandedHost)
            }
            Mode.HIDDEN -> Unit
        }

        if (tickers.isNotEmpty()) startTicking() else stopTicking()
    }

    /** Prevents the compact pill (and optional right-side satellite bubble) from clipping past the screen edge. */
    private fun maxCompactWidth(g: Geo, reserveBubble: Boolean): Int {
        val bubbleSpace = if (reserveBubble) g.compactH + dp(6) else 0
        return if (g.isLeftCutout) {
            (g.screenW - g.leftAnchorX - bubbleSpace - dp(12)).coerceAtLeast(g.camGap + dp(24))
        } else {
            (g.screenW - bubbleSpace * 2 - dp(24)).coerceAtLeast(g.camGap + dp(24))
        }
    }

    private fun setBubble(a: IslandActivity?) {
        val size = geo.compactH
        if (a == null) {
            bubble.isVisible = false
            bubbleW = 0
            (leftSpacer.layoutParams as LinearLayout.LayoutParams).width = 0
        } else {
            bubbleCircle.removeAllViews()
            val inner = size - dp(10)
            bubbleCircle.addView(binder.bubbleIcon(a, inner), FrameLayout.LayoutParams(inner, inner, Gravity.CENTER))
            val badge = IslandStack.badge(stack.hidden)
            bubbleBadge.text = badge ?: ""
            bubbleBadge.isVisible = badge != null
            bubbleBadge.minWidth = dp(14)
            bubbleBadge.setPadding(dp(3), 0, dp(3), 0)
            bubble.contentDescription = IslandStack.bubbleDescription(a.title, stack.hidden)
            bubble.isVisible = true
            (bubble.layoutParams as LinearLayout.LayoutParams).apply {
                width = size
                height = size
            }
            bubbleW = size + dp(6)
            // Keep left spacer at 0 on left-cutout phones so the pill stays glued to the lens
            (leftSpacer.layoutParams as LinearLayout.LayoutParams).width = if (geo.isLeftCutout) 0 else bubbleW
        }
        leftSpacer.requestLayout()
    }

    private fun sigOf(a: IslandActivity?): String = if (a == null) "-" else listOf(
        a.id, a.kind, a.title, a.text, a.compactText, a.progress, a.indeterminate, a.chronoBase,
        a.countDown, a.incoming, a.isPlaying, a.accent, a.image?.let { imageSig(it) },
        a.actions.joinToString(",") { it.title }, hideContent(a),
    ).joinToString("¦")

    private fun imageSig(b: Bitmap): String = try {
        var h = 17
        for (i in 0 until 4) {
            for (j in 0 until 4) {
                h = h * 31 + b.getPixel((b.width - 1) * (2 * i + 1) / 8, (b.height - 1) * (2 * j + 1) / 8)
            }
        }
        "${b.width}x${b.height}:$h"
    } catch (_: Exception) {
        "${b.width}x${b.height}:${b.generationId}"
    }

    // ------------------------------------------------------------------ idle info pill

    private fun bindInfoPill() {
        val now = idleNow()
        val l = IdleInfo.cell(prefs.idleLeft, now)
        val r = IdleInfo.cell(prefs.idleRight, now)
        val key = "$l|$r"
        if (key == idleKey) return
        idleKey = key
        binder.bindIdle(l, r, compactLeft, compactRight, (geo.compactH * 0.74f).roundToInt())
        pill.contentDescription = IdleInfo.spoken(l, r)
    }

    private fun idleNow(): IdleInfo.Now {
        val c = Calendar.getInstance()
        val bm = ctx.getSystemService(BatteryManager::class.java)
        val level = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val alarm = try {
            ctx.getSystemService(AlarmManager::class.java)?.nextAlarmClock?.triggerTime
                ?.takeIf { it - System.currentTimeMillis() in 0..(24 * 3600_000L) }
                ?.let { t ->
                    Calendar.getInstance().apply { timeInMillis = t }
                        .let { it.get(Calendar.HOUR_OF_DAY) to it.get(Calendar.MINUTE) }
                }
        } catch (_: Exception) {
            null
        }
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = try { cm?.getNetworkCapabilities(cm.activeNetwork) } catch (_: Exception) { null }
        val net = when {
            caps == null -> IdleInfo.Net.OFFLINE
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> IdleInfo.Net.WIFI
            else -> IdleInfo.Net.MOBILE
        }
        if (prefs.idleLeft == IdleInfo.Item.UNREAD || prefs.idleRight == IdleInfo.Item.UNREAD) {
            refreshUnread()
        }
        return IdleInfo.Now(
            c.get(Calendar.HOUR_OF_DAY),
            c.get(Calendar.MINUTE),
            DateFormat.is24HourFormat(ctx),
            SimpleDateFormat("EEE", Locale.getDefault()).format(c.time),
            c.get(Calendar.DAY_OF_MONTH),
            level,
            bm?.isCharging == true,
            alarm,
            inboxUnread,
            net,
        )
    }

    private fun refreshUnread(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - unreadAt < UNREAD_CACHE_MS) return
        unreadAt = now
        Thread {
            val n = try { InboxStore.unreadCount(ctx) } catch (_: Exception) { 0 }
            handler.post { inboxUnread = n }
        }.start()
    }

    // ------------------------------------------------------------------ styling, animation & window

    private fun pillRadius(h: Int): Float = h / 2f * prefs.roundness

    private fun withAlpha(alpha: Int, color: Int): Int {
        val a = alpha.coerceIn(0, 255)
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }

    override val palette get() = Themes.byId(prefs.theme)

    private fun applyLook(a: IslandActivity?, idle: Boolean = false) {
        if (idle) {
            pillBg.setColor(if (prefs.calibrate) 0xCCFF3B30.toInt() else Color.BLACK)
            pillBg.setStroke(0, Color.TRANSPARENT)
            return
        }
        val p = palette
        val alpha = (255 * prefs.opacity * p.bgAlpha).roundToInt().coerceIn(40, 255)
        val col = withAlpha(alpha, p.bg)
        pillBg.setColor(col)
        when {
            a?.kind == Kind.MEDIA -> pillBg.setStroke(dp(1.5f), withAlpha(0xCC, a.accent))
            prefs.outline -> pillBg.setStroke(dp(1.5f), withAlpha(0x99, a?.accent ?: p.fg))
            p.stroke != 0 -> pillBg.setStroke(dp(1f), p.stroke)
            else -> pillBg.setStroke(dp(1f), 0x26FFFFFF)
        }
        (bubbleCircle.background as? GradientDrawable)?.setColor(col)
    }

    private fun applyPill(w: Int, h: Int, r: Float) {
        val lp = pill.layoutParams ?: LinearLayout.LayoutParams(w, h)
        lp.width = w
        lp.height = h
        (lp as? LinearLayout.LayoutParams)?.topMargin = max(0, (geo.compactH - h) / 2)
        pill.layoutParams = lp
        pillBg.cornerRadius = r
    }

    private fun animateTo(w: Int, h: Int, r: Float) {
        animator?.cancel()
        val fw = curW
        val fh = curH
        val fr = curR

        if ((fw == w && fh == h) || reducedMotion()) {
            curW = w
            curH = h
            curR = r
            applyPill(w, h, r)
            setWindow(w, h)
            return
        }

        val slack = dp(24)
        setWindow(max(fw, w) + slack, max(fh, h) + slack)
        val speed = prefs.animSpeed.coerceAtLeast(0.25f)
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = (280f / speed).roundToInt().toLong()
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                curW = (fw + (w - fw) * t).roundToInt().coerceAtLeast(1)
                curH = (fh + (h - fh) * t).roundToInt().coerceAtLeast(1)
                curR = fr + (r - fr) * t
                applyPill(curW, curH, curR)
            }
            doOnEnd {
                curW = w
                curH = h
                curR = r
                applyPill(w, h, r)
                setWindow(w, h)
            }
            start()
        }
    }

    private fun setWindow(pillW: Int, pillH: Int) {
        if (!attached) return
        val h = max(pillH, geo.compactH)
        val y = geo.top + dp(prefs.offsetY)
        val w = pillW + if (geo.isLeftCutout) bubbleW else bubbleW * 2

        val leftAnchored = geo.isLeftCutout && mode != Mode.EXPANDED && !isIdleDot
        val targetX = when {
            mode == Mode.EXPANDED -> ((geo.screenW - w) / 2).coerceAtLeast(dp(8))
            isIdleDot -> (geo.cx - (w / 2) + dp(prefs.offsetX)).coerceAtLeast(0)
            leftAnchored -> (geo.leftAnchorX + dp(prefs.offsetX)).coerceAtLeast(0)
            else -> (geo.cx + dp(prefs.offsetX)) - (w / 2)
        }

        if (touchAttached) {
            params.width = geo.screenW
            params.x = 0
        } else {
            params.width = w
            params.x = targetX
        }
        params.height = h
        params.y = y

        root.gravity = Gravity.TOP or if (leftAnchored) Gravity.START else Gravity.CENTER_HORIZONTAL
        root.setPadding(if (leftAnchored && touchAttached) targetX else 0, 0, 0, 0)
        applyWindow(root, params, touch = false)

        touchParams.width = w
        touchParams.height = h
        touchParams.x = targetX
        touchParams.y = y
        if (touchAttached) applyWindow(touchView, touchParams, touch = true)
    }

    private fun setTouchable(on: Boolean) {
        val lp = if (touchAttached) touchParams else params
        lp.flags = if (on) {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
    }

    private fun applyWindow(v: View, p: WindowManager.LayoutParams, touch: Boolean) {
        val k = "${p.x},${p.y},${p.width},${p.height},${p.flags},${p.softInputMode}"
        if (k == (if (touch) touchApplied else drawApplied)) return
        try {
            wm.updateViewLayout(v, p)
            if (touch) touchApplied = k else drawApplied = k
        } catch (_: Exception) {
        }
    }

    private fun forward(e: MotionEvent, hover: Boolean): Boolean {
        if (!attached) return false
        root.getLocationOnScreen(rootLoc)
        val ev = MotionEvent.obtain(e)
        ev.offsetLocation(e.rawX - e.x - rootLoc[0], e.rawY - e.y - rootLoc[1])
        return try {
            if (hover) root.dispatchGenericMotionEvent(ev) else root.dispatchTouchEvent(ev)
        } finally {
            ev.recycle()
        }
    }

    private fun fadeIn(v: View) {
        if (reducedMotion()) {
            v.alpha = 1f
            return
        }
        v.alpha = 0f
        v.animate().alpha(1f).setStartDelay(100).setDuration(180).start()
    }

    private fun startTicking() {
        handler.removeCallbacks(tickRunnable)
        handler.post(tickRunnable)
    }

    private fun stopTicking() = handler.removeCallbacks(tickRunnable)

    // ------------------------------------------------------------------ gestures

    private val gestures = object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onDoubleTap(e: MotionEvent): Boolean {
            val act = primary
            if (mode == Mode.COMPACT && act?.kind == Kind.MEDIA) {
                media(act, ContentBinder.MediaCmd.TOGGLE)
                return true
            }
            return false
        }

        // Wait for double-tap confirmation so double-tapping music never triggers an accidental expand/open
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            when (mode) {
                Mode.IDLE -> if (dismissed.isNotEmpty()) {
                    dismissed.clear()
                    haptic()
                    refresh()
                } else {
                    bounce()
                }
                Mode.COMPACT -> primary?.let {
                    if (prefs.tapPreview && it.kind != Kind.TOOL) {
                        haptic()
                        expand(it.id)
                    } else {
                        open(it)
                    }
                }
                Mode.EXPANDED -> {
                    val id = expandedId
                    val a = if (id != null && !isPanel(id)) IslandRepository.get(id) else null
                    if (a != null && input == null) open(a) else if (input == null) collapse()
                }
                Mode.HIDDEN -> Unit
            }
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            haptic()
            when (mode) {
                Mode.IDLE -> expand(TOOLS_ID)
                Mode.COMPACT -> primary?.let { expand(it.id) }
                Mode.EXPANDED -> if (input == null) collapse()
                Mode.HIDDEN -> Unit
            }
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (abs(velocityX) < MIN_FLING_VELOCITY && abs(velocityY) < MIN_FLING_VELOCITY) return false
            if (abs(velocityY) > abs(velocityX)) {
                if (velocityY > 0) {
                    when (mode) {
                        Mode.COMPACT -> primary?.let { expand(it.id) }
                        Mode.IDLE -> if (prefs.inboxEnabled) openInboxPanel() else expand(TOOLS_ID)
                        else -> Unit
                    }
                } else {
                    when (mode) {
                        Mode.EXPANDED -> if (input == null) collapse()
                        Mode.COMPACT -> primary?.let {
                            dismissed[it.id] = it.contentHash
                            haptic()
                            refresh()
                        }
                        else -> Unit
                    }
                }
            } else {
                when (mode) {
                    Mode.EXPANDED -> if (expandedId == TOOLS_ID && input == null) {
                        val pages = ToolLayout.pages(prefs.tools, prefs.toolsPerPage).size
                        if (pages > 1) {
                            toolsPage = (toolsPage + if (velocityX < 0) 1 else pages - 1) % pages
                            haptic()
                            rescheduleCollapse()
                            lastKey = ""
                            lastSig = ""
                            refresh()
                        } else {
                            collapse()
                        }
                    } else if (input == null) {
                        collapse()
                    }
                    Mode.COMPACT -> primary?.let {
                        dismissed[it.id] = it.contentHash
                        haptic()
                        refresh()
                    }
                    else -> Unit
                }
            }
            return true
        }
    }

    private fun bounce() {
        if (reducedMotion()) return
        pill.animate().scaleX(1.08f).scaleY(1.08f).setDuration(90).withEndAction {
            pill.animate().scaleX(1f).scaleY(1f).setInterpolator(DecelerateInterpolator()).setDuration(220).start()
        }.start()
    }

    private fun expand(id: String) {
        expandedId = id
        stickyPeekId = null
        rescheduleCollapse()
        refresh()
    }

    private fun rescheduleCollapse(ms: Long = COLLAPSE_TIMEOUT_MS) {
        handler.removeCallbacks(collapseRunnable)
        handler.postDelayed(collapseRunnable, a11yTimeout(ms))
    }

    private fun a11yTimeout(ms: Long): Long = try {
        ctx.getSystemService(AccessibilityManager::class.java)
            ?.getRecommendedTimeoutMillis(
                ms.toInt(),
                AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS,
            )?.toLong()?.coerceAtLeast(ms) ?: ms
    } catch (_: Exception) {
        ms
    }

    private fun reducedMotion(): Boolean =
        !ValueAnimator.areAnimatorsEnabled() ||
            Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

    fun collapse() {
        handler.removeCallbacks(collapseRunnable)
        val wasInput = input != null
        expandedId = null
        stickyPeekId = null
        if (wasInput) endInput()
        refresh(force = true)
    }

    fun onPeek(id: String) {
        IslandDebug.lastPeek = "$id (blocked)"
        if (!prefs.peek || input != null) return
        val a = IslandRepository.get(id) ?: return
        if (!isVisible(a) || (hiddenByEnvironment() && a.kind != Kind.CALL)) return
        IslandDebug.lastPeek = "$id ${a.kind}"
        if (expandedId != null && expandedId != id && stickyPeekId == null && a.kind != Kind.CALL) return
        expandedId = id
        haptic()
        handler.removeCallbacks(collapseRunnable)
        if (a.peekMs > 0) {
            stickyPeekId = null
            handler.postDelayed(collapseRunnable, a11yTimeout(a.peekMs))
        } else {
            stickyPeekId = id
        }
        refresh()
    }

    private fun haptic() {
        if (prefs.haptics) IslandTools.tick(ctx)
    }

    // ------------------------------------------------------------------ ContentBinder.Host

    override fun hideContent(a: IslandActivity): Boolean {
        if (!prefs.privacyLock || (a.kind != Kind.MESSAGE && a.kind != Kind.GENERIC)) return false
        return ctx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
    }

    override fun open(a: IslandActivity) {
        haptic()
        when {
            a.onTap != null -> a.onTap.invoke()
            a.contentIntent == null && (a.packageName == ctx.packageName || a.id.startsWith("mod:")) -> {
                expand(a.id)
                return
            }
            else -> launch(a.contentIntent, a.packageName)
        }
        if (mode == Mode.EXPANDED) collapse()
        if (a.kind == Kind.MESSAGE || a.kind == Kind.GENERIC) IslandRepository.remove(a.id)
    }

    override fun perform(a: IslandActivity, act: IslandAction) {
        haptic()
        when {
            act.onInput != null -> {
                val replyTo = if (a.kind == Kind.MESSAGE && !a.text.isNullOrBlank()) {
                    a.title.toString() to a.text.toString()
                } else {
                    null
                }
                startInput(a.id, act.inputHint ?: "Reply…", replyTo, act.onInput)
                return
            }
            act.onClick != null -> act.onClick.invoke()
            act.intent != null -> sendPending(act.intent)
        }
        if (a.kind == Kind.MESSAGE) IslandRepository.remove(a.id)
        collapse()
    }

    override fun stackPick(id: String) {
        haptic()
        preferredId = id
        val a = IslandRepository.get(id)
        if (a != null && (a.actions.isNotEmpty() || a.text != null)) expand(id) else collapse()
    }

    override fun media(a: IslandActivity, cmd: ContentBinder.MediaCmd) {
        haptic()
        val c = a.media ?: return
        val tc = c.transportControls
        when (cmd) {
            ContentBinder.MediaCmd.PREV -> tc.skipToPrevious()
            ContentBinder.MediaCmd.NEXT -> tc.skipToNext()
            ContentBinder.MediaCmd.TOGGLE -> if (a.isPlaying) tc.pause() else tc.play()
        }
        rescheduleCollapse()
    }

    private fun toolCell(id: String): ContentBinder.ToolCell? {
        if (id.startsWith(ModuleRegistry.TOOL_PREFIX)) {
            val t = ModuleRegistry.tool(id) ?: return null
            return ContentBinder.ToolCell(id, t.label, t.icon?.constantState?.newDrawable()?.mutate() ?: t.icon, tint = true, active = false)
        }
        if (ToolCatalog.isApp(id)) {
            val pkg = ToolCatalog.appPackage(id)
            val icon = NotificationParser.appIcon(ctx, pkg) ?: return null
            return ContentBinder.ToolCell(id, NotificationParser.appLabel(ctx, pkg), icon, tint = false, active = false)
        }
        val d = ToolCatalog.def(id) ?: return null
        val active = when (id) {
            "torch" -> IslandRepository.torchOn.value
            "dnd" -> ctx.getSystemService(NotificationManager::class.java)?.currentInterruptionFilter
                .let { it != null && it != NotificationManager.INTERRUPTION_FILTER_ALL }
            else -> false
        }
        val label = if (active && d.activeLabel != null) d.activeLabel else d.label
        return ContentBinder.ToolCell(id, label, ContextCompat.getDrawable(ctx, d.icon), tint = true, active = active)
    }

    override fun toolLongPress(id: String) {
        if (!id.startsWith(ModuleRegistry.TOOL_PREFIX)) return
        val t = ModuleRegistry.tool(id) ?: return
        haptic()
        val info = ModuleRegistry.modules.value.firstOrNull { it.pkg == t.pkg } ?: return
        val shortcuts = ModuleRegistry.tools.value.filter { it.pkg == t.pkg }.joinToString(" · ") { it.label }
        val menuId = "sys:modmenu"
        IslandRepository.upsert(
            IslandActivity(
                id = menuId,
                kind = Kind.SYSTEM,
                packageName = ctx.packageName,
                title = info.label,
                text = "Shortcuts: $shortcuts",
                icon = info.icon,
                accent = Colors.BLUE,
                compactText = info.label,
                expiresAt = System.currentTimeMillis() + COLLAPSE_TIMEOUT_MS,
                contentHash = id.hashCode(),
                actions = listOf(
                    IslandAction(
                        "Open",
                        style = ActionStyle.POSITIVE,
                        onClick = {
                            IslandRepository.remove(menuId)
                            ModuleRegistry.openModule(ctx, info)
                        },
                    ),
                    IslandAction(
                        "Manage",
                        onClick = {
                            IslandRepository.remove(menuId)
                            launchIntent(
                                Intent(ctx, MainActivity::class.java)
                                    .putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_MODULES)
                                    .putExtra(MainActivity.EXTRA_MODULE, info.pkg),
                            )
                        },
                    ),
                    IslandAction(
                        "Remove",
                        style = ActionStyle.NEGATIVE,
                        onClick = {
                            IslandRepository.remove(menuId)
                            ModuleRegistry.setToolShown(id, false)
                        },
                    ),
                ),
            ),
        )
        expand(menuId)
    }

    override fun tool(id: String) {
        haptic()
        fun global(action: Int) {
            collapse()
            handler.postDelayed({ globalAction(action) }, 350)
        }
        when {
            id == "torch" -> {
                IslandTools.toggleTorch(ctx)
                handler.postDelayed({ collapse() }, 250)
            }
            id == "timer:custom" -> startInput(TOOLS_ID, "Minutes (e.g. 12)…") { txt ->
                txt.trim().toDoubleOrNull()?.takeIf { it > 0 }?.let { IslandTools.startTimer(ctx, (it * 60_000).toLong()) }
            }
            id.startsWith(ToolCatalog.TIMER_PREFIX) -> {
                id.removePrefix(ToolCatalog.TIMER_PREFIX).toLongOrNull()?.let { IslandTools.startTimer(ctx, it * 60_000) }
                collapse()
            }
            id == "stopwatch" -> {
                IslandTools.startStopwatch(ctx)
                collapse()
            }
            id == "screenshot" -> {
                collapse()
                handler.postDelayed({ globalAction(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT) }, 450)
            }
            id == "note" -> startInput(TOOLS_ID, "Pin a note to the island…") { IslandTools.pinNote(ctx, it) }
            id == "inbox" -> openInboxPanel()
            id == "otp" -> copyLatestOtp()
            id == "digest" -> catchUp()
            id == "lock" -> global(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
            id == "power" -> global(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG)
            id == "recents" -> global(AccessibilityService.GLOBAL_ACTION_RECENTS)
            id == "split" -> global(AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
            id == "shade" -> global(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            id == "qs" -> global(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
            id == "play" -> mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            id == "next" -> mediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
            id == "prev" -> mediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            id == "wifi" -> {
                collapse()
                launchIntent(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY))
            }
            id == "bt" -> {
                collapse()
                launchIntent(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            }
            id == "nfc" -> {
                collapse()
                launchIntent(Intent(Settings.Panel.ACTION_NFC))
            }
            id == "volume" -> {
                collapse()
                launchIntent(Intent(Settings.Panel.ACTION_VOLUME))
            }
            id == "ringer" -> cycleRinger()
            id == "dnd" -> toggleDnd()
            id.startsWith(ModuleRegistry.TOOL_PREFIX) -> {
                collapse()
                ModuleRegistry.toolTapped(id)
            }
            ToolCatalog.isApp(id) -> {
                collapse()
                ctx.packageManager.getLaunchIntentForPackage(ToolCatalog.appPackage(id))?.let { launchIntent(it) }
            }
        }
    }

    private fun mediaKey(code: Int) {
        val am = ctx.getSystemService(AudioManager::class.java) ?: return
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        rescheduleCollapse(3000)
    }

    private fun cycleRinger() {
        val am = ctx.getSystemService(AudioManager::class.java) ?: return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val next = when (am.ringerMode) {
            AudioManager.RINGER_MODE_NORMAL -> AudioManager.RINGER_MODE_VIBRATE
            AudioManager.RINGER_MODE_VIBRATE -> if (nm?.isNotificationPolicyAccessGranted == true) {
                AudioManager.RINGER_MODE_SILENT
            } else {
                AudioManager.RINGER_MODE_NORMAL
            }
            else -> AudioManager.RINGER_MODE_NORMAL
        }
        try { am.ringerMode = next } catch (_: Exception) {}
        collapse()
    }

    private fun toggleDnd() {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        collapse()
        if (!nm.isNotificationPolicyAccessGranted) {
            flash("Allow Do Not Disturb access", "Find Left Dynamic Island in the list and switch it on")
            launchIntent(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            return
        }
        val on = nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        nm.setInterruptionFilter(
            if (on) NotificationManager.INTERRUPTION_FILTER_ALL else NotificationManager.INTERRUPTION_FILTER_PRIORITY,
        )
    }

    private fun copyLatestOtp() {
        Thread {
            val otp = try { InboxStore.latestOtp(ctx) } catch (_: Exception) { null }
            handler.post {
                collapse()
                if (otp != null) {
                    ctx.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("OTP", otp))
                    flash("OTP $otp copied", "Paste it where you need it")
                } else {
                    flash("No recent OTP", "Nothing in the last 15 minutes")
                }
            }
        }.start()
    }

    private fun flash(title: String, text: String) {
        val now = System.currentTimeMillis()
        IslandRepository.upsert(
            IslandActivity(
                id = "sys",
                kind = Kind.SYSTEM,
                packageName = ctx.packageName,
                title = title,
                text = text,
                icon = ContextCompat.getDrawable(ctx, R.drawable.ic_key),
                tintIcon = true,
                accent = Colors.GREEN,
                compactText = title,
                expiresAt = now + 2600,
                contentHash = now.toInt(),
            ),
        )
    }

    // ------------------------------------------------------------------ inbox panel

    private fun openInboxPanel() {
        loadInbox()
        expand(INBOX_ID)
    }

    private fun loadInbox() {
        Thread {
            val list = try {
                InboxStore.query(ctx, limit = 60).distinctBy { it.pkg + "|" + it.title }.take(5)
            } catch (_: Exception) {
                emptyList()
            }
            val unread = try { InboxStore.unreadCount(ctx) } catch (_: Exception) { 0 }
            handler.post {
                inboxCache = list
                inboxUnread = unread
                if (expandedId == INBOX_ID) {
                    lastKey = ""
                    lastSig = ""
                    refresh()
                }
            }
        }.start()
    }

    fun onInboxChanged() {
        if (expandedId == INBOX_ID && input == null) loadInbox()
        refreshUnread(force = true)
    }

    override fun openInbox(e: InboxEntry) {
        haptic()
        InboxStore.markRead(ctx, e.id)
        collapse()
        val pi = InboxStore.liveIntents[e.key]
        if (pi != null) {
            launch(pi, e.pkg)
        } else {
            ctx.packageManager.getLaunchIntentForPackage(e.pkg)?.let { launchIntent(it) }
        }
    }

    override fun inboxAction(action: String) {
        haptic()
        when (action) {
            "clear" -> {
                InboxStore.clearAll(ctx)
                inboxCache = emptyList()
                inboxUnread = 0
                lastKey = ""
                lastSig = ""
                refresh(force = true)
            }
            "all" -> {
                collapse()
                launchIntent(Intent(ctx, InboxActivity::class.java))
            }
        }
    }

    private fun isLocked(): Boolean =
        prefs.privacyLock && ctx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    private fun launchIntent(intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(
            ctx,
            intent.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        if (!sendPending(pi)) {
            try { ctx.startActivity(intent) } catch (_: Exception) {}
        }
    }

    override fun addTicker(t: () -> Unit) {
        tickers += t
    }

    // ------------------------------------------------------------------ inline text input

    override fun submitInput(text: String) {
        val i = input ?: return
        if (text.isNotBlank()) i.onSend(text.trim())
        endInput()
        if (inputFor != TOOLS_ID) {
            primary?.takeIf { it.kind == Kind.MESSAGE }?.let { IslandRepository.remove(it.id) }
        }
        collapse()
    }

    override fun cancelInput() {
        endInput()
        collapse()
    }

    private fun startInput(forId: String, hint: String, replyTo: Pair<String, String>? = null, onSend: (String) -> Unit) {
        handler.removeCallbacks(collapseRunnable)
        val newInput = ContentBinder.InputState(hint, onSend, replyTo)
        input = newInput
        inputFor = forId
        expandedId = forId
        stickyPeekId = null
        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        refresh(force = true)
        handler.postDelayed({
            if (this.input !== newInput) return@postDelayed
            val et = newInput.editText ?: return@postDelayed
            et.requestFocus()
            ctx.getSystemService(InputMethodManager::class.java)?.showSoftInput(et, InputMethodManager.SHOW_IMPLICIT)
        }, 200)
    }

    private fun endInput() {
        input?.let { i ->
            if (i.loading) {
                i.requestId?.let { id -> ai?.cancel(id) }
                i.loading = false
                AiGate.release(REPLY_LABEL)
            }
            i.editText?.windowToken?.let { token ->
                ctx.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(token, 0)
            }
        }
        input = null
        inputFor = null
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        if (attached) applyWindow(root, params, touch = false)
    }

    // ------------------------------------------------------------------ Catch me up (Smart Inbox)

    private fun digestCard(
        title: String,
        text: String,
        actions: List<IslandAction>,
        done: Boolean,
        progress: Float? = null,
    ) = IslandActivity(
        id = DIGEST_ID,
        kind = Kind.LIVE,
        packageName = ctx.packageName,
        title = title,
        text = text,
        icon = ContextCompat.getDrawable(ctx, R.drawable.ic_spark),
        tintIcon = true,
        accent = Colors.PURPLE,
        compactText = if (done) "Catch-up" else "…",
        indeterminate = !done && progress == null,
        actions = actions,
        expiresAt = System.currentTimeMillis() + if (done) 120_000 else 600_000,
        contentHash = 7,
        onTap = {
            IslandRepository.remove(DIGEST_ID)
            launchIntent(Intent(ctx, InboxActivity::class.java))
        },
    )

    private fun renderDigest(st: CatchUp.State) {
        val openInbox = IslandAction(
            "Open Inbox",
            onClick = {
                closeDigest()
                launchIntent(Intent(ctx, InboxActivity::class.java))
            },
        )
        val card = when (st) {
            is CatchUp.State.Working -> digestCard(
                "Catching Up · ${CatchUp.elapsed(st)} s",
                st.text?.takeIf { it.isNotBlank() }?.let { SmartInbox.forIsland(it) } ?: CatchUp.stepText(st),
                listOf(IslandAction("Cancel", onClick = { CatchUp.cancel() })),
                done = false,
            )
            is CatchUp.State.Done -> digestCard(
                if (st.unchanged) "Catch-Up · nothing new" else "Catch-Up · ${st.count} notifications",
                SmartInbox.forIsland(st.text),
                listOf(openInbox, IslandAction("Mark Read", onClick = { InboxStore.markAllRead(ctx); closeDigest() })),
                done = true,
            )
            CatchUp.State.Empty -> digestCard(
                "All Caught Up",
                "Nothing new in the last day.",
                listOf(openInbox),
                done = true,
            )
            is CatchUp.State.Failed -> digestCard(
                st.title,
                st.message,
                when (st.reason) {
                    CatchUp.Reason.BUSY, CatchUp.Reason.ERROR -> listOf(
                        IslandAction("Try Again", onClick = { CatchUp.dismiss(); catchUp() }),
                    )
                    CatchUp.Reason.OFF -> listOf(
                        IslandAction(
                            "Settings",
                            onClick = {
                                closeDigest()
                                launchIntent(
                                    Intent(ctx, MainActivity::class.java)
                                        .putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_SETTINGS),
                                )
                            },
                        ),
                    )
                    else -> listOf(
                        IslandAction("Open AI Engine", onClick = { closeDigest(); AiClient.openEngineApp(ctx) }),
                    )
                },
                done = true,
            )
            CatchUp.State.Idle -> {
                closeDigest()
                return
            }
        }
        IslandRepository.upsert(card)
    }

    private fun closeDigest() {
        digestShown = false
        CatchUp.removeListener(digestListener)
        IslandRepository.remove(DIGEST_ID)
        CatchUp.dismiss()
    }

    private fun catchUp() {
        if (isLocked()) {
            IslandRepository.upsert(
                digestCard(
                    "Unlock to Catch Up",
                    "Your catch-up includes message text, so it's hidden on the lock screen.",
                    emptyList(),
                    done = true,
                ),
            )
            expand(DIGEST_ID)
            return
        }
        if (!CatchUp.running) CatchUp.start(ctx)
        if (!digestShown) {
            digestShown = true
            CatchUp.addListener(digestListener)
        } else {
            renderDigest(CatchUp.state)
        }
        expand(DIGEST_ID)
    }

    // ------------------------------------------------------------------ Smart replies

    override val smartReplies: Boolean
        get() = prefs.smartReplies && AiClient.isTrusted(ctx)

    override fun suggestReplies(input: ContentBinder.InputState) {
        val (from, msg) = input.replyTo ?: return
        if (input.loading) return
        if (!AiGate.tryAcquire(REPLY_LABEL)) {
            Toast.makeText(ctx, AiGate.busyMessage(), Toast.LENGTH_SHORT).show()
            return
        }
        input.loading = true
        input.suggestions = null
        binder.fillReplyChips(input, primary?.accent ?: Colors.BLUE)
        val client = ai ?: AiClient(ctx).also { ai = it }
        input.requestId = client.generate(
            system = SmartInbox.REPLY_SYSTEM,
            prompt = SmartInbox.replyPrompt(from, msg),
            maxTokens = SmartInbox.REPLY_TOKENS,
            temperature = 0.7f,
            wait = false,
            onDone = { text ->
                AiGate.release(REPLY_LABEL)
                input.loading = false
                input.suggestions = SmartInbox.parseReplies(text)
                if (this.input === input) {
                    binder.fillReplyChips(input, primary?.accent ?: Colors.BLUE)
                }
            },
            onError = { _, errMsg ->
                AiGate.release(REPLY_LABEL)
                input.loading = false
                input.suggestions = emptyList()
                if (this.input === input) {
                    binder.fillReplyChips(input, primary?.accent ?: Colors.BLUE)
                    Toast.makeText(ctx, errMsg, Toast.LENGTH_SHORT).show()
                }
            },
        )
        handler.removeCallbacks(collapseRunnable)
    }

    // ------------------------------------------------------------------ launching

    private fun bgStartOptions() = ActivityOptions.makeBasic().apply {
        if (Build.VERSION.SDK_INT >= 34) {
            @Suppress("DEPRECATION")
            setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
        }
    }.toBundle()

    private fun sendPending(pi: PendingIntent): Boolean = try {
        pi.send(ctx, 0, null, null, null, null, bgStartOptions())
        true
    } catch (_: Exception) {
        false
    }

    private fun launch(pi: PendingIntent?, pkg: String) {
        if (pi != null && sendPending(pi)) return
        try {
            ctx.packageManager.getLaunchIntentForPackage(pkg)?.let {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(it)
            }
        } catch (_: Exception) {
        }
    }
}
```