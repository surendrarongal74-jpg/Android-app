package com.freefall.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.*
import kotlin.coroutines.resume

/**
 * The accessibility service is FreeFall's hands and eyes: it reads every app's screen,
 * taps/types/scrolls, and draws the floating mic bubble and the status "island" over any app.
 */
class AgentService : AccessibilityService() {

    companion object {
        @Volatile var instance: AgentService? = null
        val running: Boolean get() = instance != null
    }

    lateinit var reader: ScreenReader
    private lateinit var prefs: Prefs
    private lateinit var router: LlmRouter
    private lateinit var voice: Voice
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var agentJob: Job? = null
    @Volatile private var lastEventAt = 0L

    private lateinit var wm: WindowManager
    private var island: LinearLayout? = null
    private var islandText: TextView? = null
    private var islandButton: TextView? = null
    private var bubble: TextView? = null
    private var islandAction: (() -> Unit)? = null

    private val risky = Regex(
        "\\b(send|pay|buy|order|place order|purchase|checkout|delete|remove|post|publish|share|transfer|confirm|book|subscribe|uninstall|call|reply)\\b|" +
            "भेजें|भेजो|भुगतान|खरीद|हटाएं|पोस्ट|పంపు|పంపండి|చెల్లించు|తొలగించు|అనుప్పు|அனுப்பு|செலுத்து|நீக்கு",
        RegexOption.IGNORE_CASE
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        prefs = Prefs(this)
        router = LlmRouter(prefs)
        voice = Voice(this, prefs)
        reader = ScreenReader(this)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        if (prefs.showBubble) showBubble()
        scope.launch(Dispatchers.IO) { AppIndex.all(this@AgentService) }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        lastEventAt = System.currentTimeMillis()
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        agentJob?.cancel()
        scope.cancel()
        voice.shutdown()
        removeViews()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- public entry points

    /** Start listening; called by the bubble, the app's mic button, or the Assist gesture. */
    fun startVoice() {
        if (agentJob?.isActive == true) { stopAgent(); return }
        vibrate()
        showIsland("Listening…", "Stop") { stopListening(); hideIsland() }
        listen(object : Voice.Listener {
            override fun onPartial(text: String) {
                showIsland("“$text”", "Stop") { stopListening(); hideIsland() }
            }
            override fun onFinal(text: String) {
                // Stardive trick: an app named in the command is safe to open, so open it now,
                // before the first AI call, and the agent starts already inside it.
                AppIndex.mentionedIn(this@AgentService, text)?.let { AppIndex.launch(this@AgentService, it) }
                runGoal(text)
            }
            override fun onError(message: String) {
                showIsland(message, "OK") { hideIsland() }
                scope.launch { delay(2500); if (agentJob?.isActive != true) hideIsland() }
            }
        })
    }

    /**
     * Android only lets a foreground app use the microphone, so speech runs inside a tiny
     * see-through activity that closes the moment you finish talking.
     */
    fun listen(l: Voice.Listener) {
        ListenActivity.pending = l
        startActivity(Intent(this, ListenActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS))
    }

    fun stopListening() {
        ListenActivity.pending = null
        ListenActivity.current?.finish()
    }

    fun runGoal(goal: String) {
        agentJob?.cancel()
        val agent = Agent(this, router, prefs)
        agentJob = scope.launch {
            showIsland("“$goal”", "Stop") { stopAgent() }
            val result = try {
                agent.run(goal, ui)
            } catch (e: CancellationException) {
                "Stopped"
            } catch (e: LlmRouter.AllRoutesFailed) {
                "No free AI answered right now. Add a free key in FreeFall for more capacity."
            } catch (e: Exception) {
                "Error: ${e.message}"
            }
            showIsland(result, "OK") { hideIsland() }
            voice.speak(result)
            delay(6000)
            if (agentJob?.isActive != true) hideIsland()
        }
    }

    fun stopAgent() {
        agentJob?.cancel()
        stopListening()
        showIsland("Stopped", "OK") { hideIsland() }
    }

    fun setBubbleVisible(show: Boolean) { if (show) showBubble() else bubble?.let { runCatching { wm.removeView(it) }; bubble = null } }

    // ---------------------------------------------------------------- UI bridge for the agent

    private val ui = object : Agent.Ui {
        override fun status(text: String) = showIsland(text, "Stop") { stopAgent() }

        override suspend fun confirmRisky(what: String): Boolean {
            vibrate()
            var cancelled = false
            for (s in 3 downTo 1) {
                showIsland("About to: ${what.take(60)}  ($s)", "Cancel") { cancelled = true }
                delay(1000)
                if (cancelled) return false
            }
            return true
        }

        override suspend fun askUser(question: String): String? {
            voice.speak(question)
            delay((question.length * 55L).coerceIn(600, 4000))
            return withTimeoutOrNull(20_000) {
                suspendCancellableCoroutine { cont ->
                    showIsland(question, "Skip") { if (cont.isActive) cont.resume(null) }
                    listen(object : Voice.Listener {
                        override fun onPartial(text: String) = showIsland("“$text”", "Skip") { if (cont.isActive) cont.resume(null) }
                        override fun onFinal(text: String) { if (cont.isActive) cont.resume(text) }
                        override fun onError(message: String) { if (cont.isActive) cont.resume(null) }
                    })
                }
            }
        }
    }

    // ---------------------------------------------------------------- actions

    fun screenRect(): Rect {
        val m = resources.displayMetrics
        return Rect(0, 0, m.widthPixels, m.heightPixels)
    }

    fun isRisky(el: ScreenReader.El): Boolean = risky.containsMatchIn(el.label)

    /** Waits until the app stops changing (max ~1.6 s) so the next screen read is fresh. */
    suspend fun awaitIdle() {
        delay(250)
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - lastEventAt < 220 && System.currentTimeMillis() - start < 1400) delay(60)
    }

    suspend fun perform(a: Agent.Action, s: ScreenReader.Screen): Boolean = when (a) {
        is Agent.Action.Tap -> s.elements.getOrNull(a.n - 1)?.let { click(it, long = false) } ?: false
        is Agent.Action.LongPress -> s.elements.getOrNull(a.n - 1)?.let { click(it, long = true) } ?: false
        is Agent.Action.Type -> type(a.n?.let { s.elements.getOrNull(it - 1) }, a.text)
        is Agent.Action.Enter -> enter()
        is Agent.Action.Scroll -> scroll(a.down, a.n?.let { s.elements.getOrNull(it - 1) })
        is Agent.Action.Swipe -> swipe(a.left)
        is Agent.Action.Back -> performGlobalAction(GLOBAL_ACTION_BACK)
        is Agent.Action.Home -> performGlobalAction(GLOBAL_ACTION_HOME)
        is Agent.Action.Recents -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        is Agent.Action.Notifications -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        is Agent.Action.Open -> AppIndex.find(this, a.app)?.let { AppIndex.launch(this, it) } ?: false
        is Agent.Action.Url -> runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(a.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
        }.getOrDefault(false)
        is Agent.Action.Wait -> { delay(1200); true }
        is Agent.Action.Ask, is Agent.Action.Done -> true
    }

    private suspend fun click(el: ScreenReader.El, long: Boolean): Boolean {
        val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        var n: AccessibilityNodeInfo? = el.node
        var hops = 0
        while (n != null && hops < 6) {
            if ((if (long) n.isLongClickable else n.isClickable) && n.performAction(action)) return true
            n = n.parent
            hops++
        }
        return gestureTap(el.bounds.centerX().toFloat(), el.bounds.centerY().toFloat(), if (long) 650 else 40)
    }

    private suspend fun type(el: ScreenReader.El?, text: String): Boolean {
        var target: AccessibilityNodeInfo? = el?.node
        if (target != null && !target.isEditable) {
            click(el!!, false)
            delay(250)
            target = null
        }
        if (target == null) target = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (target == null) target = findFirstEditable(rootInActiveWindow)
        target ?: return false
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findFirstEditable(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (n == null) return null
        if (n.isEditable && n.isVisibleToUser) return n
        for (i in 0 until n.childCount) findFirstEditable(n.getChild(i))?.let { return it }
        return null
    }

    private suspend fun enter(): Boolean {
        val focused = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && Build.VERSION.SDK_INT >= 30) {
            if (focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) return true
        }
        // Fallback: tap the keyboard's action key area (bottom-right).
        val r = screenRect()
        return gestureTap(r.width() * 0.92f, r.height() * 0.95f, 40)
    }

    private suspend fun scroll(down: Boolean, el: ScreenReader.El?): Boolean {
        val target = el?.node?.takeIf { it.isScrollable } ?: largestScrollable(rootInActiveWindow)
        val act = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        if (target != null && target.performAction(act)) return true
        val r = screenRect()
        val x = r.width() / 2f
        return if (down) gestureSwipe(x, r.height() * 0.75f, x, r.height() * 0.3f)
        else gestureSwipe(x, r.height() * 0.3f, x, r.height() * 0.75f)
    }

    private fun largestScrollable(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (n == null) return null
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0
        fun walk(x: AccessibilityNodeInfo?) {
            if (x == null) return
            if (x.isScrollable && x.isVisibleToUser) {
                val b = Rect().also { x.getBoundsInScreen(it) }
                val area = b.width() * b.height()
                if (area > bestArea) { bestArea = area; best = x }
            }
            for (i in 0 until x.childCount) walk(x.getChild(i))
        }
        walk(n)
        return best
    }

    private suspend fun swipe(left: Boolean): Boolean {
        val r = screenRect()
        val y = r.height() / 2f
        return if (left) gestureSwipe(r.width() * 0.85f, y, r.width() * 0.15f, y)
        else gestureSwipe(r.width() * 0.15f, y, r.width() * 0.85f, y)
    }

    private suspend fun gestureTap(x: Float, y: Float, ms: Long): Boolean {
        val p = Path().apply { moveTo(x, y) }
        return dispatch(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, ms)).build())
    }

    private suspend fun gestureSwipe(x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
        val p = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        return dispatch(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 280)).build())
    }

    private suspend fun dispatch(g: GestureDescription): Boolean = suspendCancellableCoroutine { cont ->
        val ok = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(true) }
            override fun onCancelled(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(false) }
        }, null)
        if (!ok && cont.isActive) cont.resume(false)
    }

    // ---------------------------------------------------------------- overlay (bubble + island)

    private fun dp(v: Int): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun overlayParams(w: Int, h: Int) = WindowManager.LayoutParams(
        w, h,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    )

    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        if (bubble != null) return
        val size = dp(56)
        val v = TextView(this).apply {
            text = "🪂"
            textSize = 24f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                colors = intArrayOf(Color.parseColor("#3DA9FC"), Color.parseColor("#1B3A8C"))
            }
            elevation = dp(8).toFloat()
            contentDescription = "FreeFall: tap and speak"
        }
        val lp = overlayParams(size, size).apply {
            gravity = Gravity.TOP or Gravity.START
            x = resources.displayMetrics.widthPixels - size - dp(8)
            y = resources.displayMetrics.heightPixels / 2
        }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false; true }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) moved = true
                    if (moved) { lp.x = startX + dx.toInt(); lp.y = startY + dy.toInt(); runCatching { wm.updateViewLayout(v, lp) } }
                    true
                }
                MotionEvent.ACTION_UP -> { if (!moved) startVoice(); true }
                else -> false
            }
        }
        runCatching { wm.addView(v, lp); bubble = v }
    }

    private fun showIsland(text: String, button: String, onButton: () -> Unit) {
        islandAction = onButton
        val existing = island
        if (existing != null) {
            islandText?.text = text
            islandButton?.text = button
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply { setColor(Color.parseColor("#F2000000")); cornerRadius = dp(28).toFloat() }
            elevation = dp(10).toFloat()
        }
        val tv = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            this.text = text
        }
        val btn = TextView(this).apply {
            setTextColor(Color.parseColor("#3DA9FC"))
            textSize = 14f
            setPadding(dp(14), dp(6), dp(8), dp(6))
            this.text = button
            setOnClickListener { islandAction?.invoke() }
        }
        box.addView(tv, LinearLayout.LayoutParams(0, FrameLayout.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(btn)
        val lp = overlayParams((resources.displayMetrics.widthPixels * 0.92).toInt(), WindowManager.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(28)
        }
        runCatching { wm.addView(box, lp); island = box; islandText = tv; islandButton = btn }
    }

    private fun hideIsland() {
        island?.let { runCatching { wm.removeView(it) } }
        island = null; islandText = null; islandButton = null
    }

    private fun removeViews() {
        hideIsland()
        bubble?.let { runCatching { wm.removeView(it) } }
        bubble = null
    }

    private fun vibrate() {
        val v = getSystemService(VIBRATOR_SERVICE) as? Vibrator ?: return
        runCatching { v.vibrate(VibrationEffect.createOneShot(25, VibrationEffect.DEFAULT_AMPLITUDE)) }
    }

    @Suppress("unused")
    private fun View.gone() { visibility = View.GONE }
}
