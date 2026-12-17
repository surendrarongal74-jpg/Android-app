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
        /** MainActivity listens here to refresh its "Recent" list. */
        @Volatile var runsChanged: (() -> Unit)? = null
    }

    enum class BubbleState { IDLE, LISTENING, RUNNING }

    lateinit var reader: ScreenReader
    private lateinit var prefs: Prefs
    private lateinit var router: LlmRouter
    private lateinit var voice: Voice
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var agentJob: Job? = null
    @Volatile private var lastEventAt = 0L
    @Volatile private var listening = false

    private lateinit var wm: WindowManager
    private var island: LinearLayout? = null
    private var islandTitle: TextView? = null
    private var islandText: TextView? = null
    private var islandButton: TextView? = null
    private var bubble: TextView? = null
    private var islandAction: (() -> Unit)? = null

    private val risky = Regex(
        "\\b(send|pay|pay now|buy|buy now|place order|purchase|checkout|delete|remove|post|publish|transfer|book now|subscribe|uninstall|call|factory reset|erase)\\b|" +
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

    /**
     * Hands-free session. Tap 🪂 (or the app's mic) once: FreeFall listens, does the task, says the result
     * and listens again, over and over, until you tap 🪂 again, tap End, or say "stop".
     * v2.0 stopped listening after every task, so you had to tap again for each command.
     */
    @Volatile var sessionActive = false
        private set
    private var lastGoal = ""
    private var lastResult = ""
    private var hardErrors = 0

    private val stopWords = listOf(
        "stop", "stop listening", "exit", "quit", "bye", "goodbye", "that's all", "thats all", "cancel", "deactivate", "turn off",
        "band karo", "bas", "ruko", "बंद करो", "रुको", "बस", "ఆపు", "ఆపేయి", "ఆపండి", "చాలు", "நிறுத்து", "போதும்",
    )

    private fun isStopCommand(text: String): Boolean {
        val t = AppIndex.norm(text)
        return stopWords.any { AppIndex.norm(it) == t }
    }

    /** Called by the bubble, the app's mic button, or the Assist gesture: starts a session, or ends it. */
    fun startVoice() {
        if (sessionActive || agentJob?.isActive == true || listening) { endSession(); return }
        vibrate()
        sessionActive = prefs.continuous
        hardErrors = 0
        lastGoal = ""; lastResult = ""
        listenForCommand()
    }

    fun endSession(message: String = "FreeFall is off") {
        sessionActive = false
        agentJob?.cancel()
        stopListening()
        setBubbleState(BubbleState.IDLE)
        showIsland(message, "Tap 🪂 to start again", "OK") { hideIsland() }
        scope.launch { delay(2200); if (!sessionActive && agentJob?.isActive != true && !listening) hideIsland() }
    }

    private fun listenForCommand() {
        listening = true
        setBubbleState(BubbleState.LISTENING)
        val sub = if (sessionActive) "Say a command · say “stop” or tap End to finish" else "Speak your command"
        val btn = if (sessionActive) "End" else "Cancel"
        showIsland("Listening…", sub, btn) { endSession() }
        var alternatives: List<String> = emptyList()
        listen(object : Voice.Listener {
            override fun onPartial(text: String) {
                showIsland("“$text”", "Listening…", btn) { endSession() }
            }
            override fun onAlternatives(alts: List<String>) { alternatives = alts }
            override fun onFinal(text: String) {
                listening = false
                hardErrors = 0
                if (isStopCommand(text)) { endSession(); return }
                runGoal(text, alternatives)
            }
            override fun onError(message: String) {
                listening = false
                val silent = message == Voice.NO_SPEECH
                if (!silent) hardErrors++
                val retry = sessionActive && (silent || (Voice.isRetryable(message) && hardErrors <= 5))
                if (retry) {
                    // Nothing heard (or the recognizer was busy): just listen again. The session stays on.
                    scope.launch { delay(if (silent) 250 else 900); if (sessionActive && agentJob?.isActive != true && !listening) listenForCommand() }
                } else {
                    sessionActive = false
                    setBubbleState(BubbleState.IDLE)
                    showIsland(message, "Tap 🪂 to try again", "OK") { hideIsland() }
                    scope.launch { delay(2500); if (agentJob?.isActive != true && !listening) hideIsland() }
                }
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
        listening = false
        ListenActivity.pending = null
        ListenActivity.current?.finish()
        if (agentJob?.isActive != true) setBubbleState(BubbleState.IDLE)
    }

    /** Runs one command. A new command always replaces the old one: never two agents at once. */
    fun runGoal(goal: String, alternatives: List<String> = emptyList()) {
        val clean = goal.trim()
        if (clean.isEmpty()) return
        agentJob?.cancel()
        val agent = Agent(this, router, prefs)
        setBubbleState(BubbleState.RUNNING)
        val context = if (lastGoal.isNotEmpty()) "Previous command: \"$lastGoal\" -> result: \"${lastResult.take(120)}\"" else ""
        agentJob = scope.launch {
            showIsland("“${clean.take(80)}”", "Starting…", if (sessionActive) "End" else "Stop") { if (sessionActive) endSession() else stopAgent() }
            delay(300) // let the listening window / FreeFall's own screen get out of the way
            val result = try {
                agent.run(clean, ui, alternatives, context)
            } catch (e: CancellationException) {
                "Stopped"
            } catch (e: LlmRouter.AllRoutesFailed) {
                "No free AI answered right now. Check your internet, or add a free key in FreeFall → AI settings."
            } catch (e: Exception) {
                "Something went wrong: ${e.message ?: e.javaClass.simpleName}"
            }
            prefs.addRun(Prefs.Run(clean, agent.understood, result, System.currentTimeMillis(), agent.log.toList()))
            runsChanged?.invoke()
            lastGoal = clean; lastResult = result
            if (result == "Stopped") return@launch
            setBubbleState(if (sessionActive) BubbleState.LISTENING else BubbleState.IDLE)
            showIsland(result, agent.understood.ifEmpty { clean }.take(80), if (sessionActive) "End" else "OK") {
                if (sessionActive) endSession() else hideIsland()
            }
            // Wait for the spoken result to finish so FreeFall doesn't hear itself, then listen again.
            voice.speakAndWait(result)
            if (sessionActive) {
                delay(250)
                if (sessionActive && !listening) listenForCommand()
            } else {
                delay(6000)
                if (agentJob?.isActive != true && !listening) hideIsland()
            }
        }
    }

    /** Stops the current task. In a session, FreeFall goes back to listening; tap End to switch off. */
    fun stopAgent() {
        agentJob?.cancel()
        stopListening()
        if (sessionActive) {
            scope.launch { delay(400); if (sessionActive && !listening) listenForCommand() }
            return
        }
        setBubbleState(BubbleState.IDLE)
        showIsland("Stopped", "Nothing else will happen", "OK") { hideIsland() }
        scope.launch { delay(2500); if (agentJob?.isActive != true && !listening) hideIsland() }
    }

    val isBusy: Boolean get() = agentJob?.isActive == true

    fun setBubbleVisible(show: Boolean) { if (show) showBubble() else bubble?.let { runCatching { wm.removeView(it) }; bubble = null } }

    // ---------------------------------------------------------------- UI bridge for the agent

    private val ui = object : Agent.Ui {
        override fun status(title: String, text: String) =
            if (sessionActive) showIsland(title, text, "End") { endSession() } else showIsland(title, text, "Stop") { stopAgent() }

        override suspend fun confirmRisky(what: String): Boolean {
            vibrate()
            var cancelled = false
            for (s in 3 downTo 1) {
                showIsland("About to tap: ${what.take(60)}", "Doing it in $s s", "Cancel") { cancelled = true }
                delay(1000)
                if (cancelled) return false
            }
            return true
        }

        override suspend fun askUser(question: String): String? {
            voice.speakAndWait(question)
            return withTimeoutOrNull(20_000) {
                suspendCancellableCoroutine { cont ->
                    showIsland(question, "Listening for your answer…", "Skip") { if (cont.isActive) cont.resume(null) }
                    listen(object : Voice.Listener {
                        override fun onPartial(text: String) = showIsland(question, "“$text”", "Skip") { if (cont.isActive) cont.resume(null) }
                        override fun onFinal(text: String) { if (cont.isActive) cont.resume(text) }
                        override fun onError(message: String) { if (cont.isActive) cont.resume(null) }
                    })
                    cont.invokeOnCancellation { stopListening() }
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
    suspend fun awaitIdle(maxMs: Long = 1400) {
        delay(250)
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - lastEventAt < 220 && System.currentTimeMillis() - start < maxMs) delay(60)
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

    private fun findClickable(n: AccessibilityNodeInfo?, match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (n == null) return null
        if (n.isVisibleToUser && n.isClickable && match(n)) return n
        for (i in 0 until n.childCount) findClickable(n.getChild(i), match)?.let { return it }
        return null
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
        // v1 blindly tapped the bottom-right corner of the screen here, which hit random things.
        // Now: look for a real search/send/go button and tap that, else report failure honestly.
        val root = rootInActiveWindow ?: return false
        val words = listOf("search", "send", "go", "done", "submit", "next", "ok", "खोजें", "भेजें", "వెతకండి", "పంపు")
        val btn = findClickable(root) { n ->
            val t = ((n.text?.toString() ?: "") + " " + (n.contentDescription?.toString() ?: "")).trim().lowercase()
            t.isNotEmpty() && words.any { t == it || t.startsWith("$it ") }
        } ?: return false
        return btn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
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

    private val blue = Color.parseColor("#4F8CFF")
    private val violet = Color.parseColor("#7B5CFF")
    private val red = Color.parseColor("#FF5A6A")
    private val green = Color.parseColor("#2ED3A0")

    private var bubbleState = BubbleState.IDLE

    private fun bubbleBackground(state: BubbleState) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        colors = when (state) {
            BubbleState.IDLE -> intArrayOf(blue, violet)
            BubbleState.LISTENING -> intArrayOf(green, Color.parseColor("#11A37F"))
            BubbleState.RUNNING -> intArrayOf(red, Color.parseColor("#C2185B"))
        }
        orientation = GradientDrawable.Orientation.TL_BR
        setStroke(dp(2), Color.parseColor("#33FFFFFF"))
    }

    /** Idle 🪂, listening 🎙 (green), running ■ (red, tap to stop). */
    private fun setBubbleState(state: BubbleState) {
        bubbleState = state
        val v = bubble ?: return
        v.background = bubbleBackground(state)
        v.text = when (state) { BubbleState.IDLE -> "🪂"; BubbleState.LISTENING -> "🎙"; BubbleState.RUNNING -> "■" }
        v.setTextColor(Color.WHITE)
        v.contentDescription = when (state) {
            BubbleState.IDLE -> "FreeFall: tap and speak"
            BubbleState.LISTENING -> "FreeFall is listening. Tap to turn off"
            BubbleState.RUNNING -> "FreeFall is working. Tap to turn off"
        }
        v.animate().cancel()
        v.alpha = if (state == BubbleState.IDLE) 0.92f else 1f
        if (state != BubbleState.IDLE) v.animate().scaleX(1.08f).scaleY(1.08f).setDuration(180).withEndAction {
            v.animate().scaleX(1f).scaleY(1f).setDuration(180).start()
        }.start()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        if (bubble != null) return
        val size = dp(58)
        val v = TextView(this).apply {
            textSize = 24f
            gravity = Gravity.CENTER
            elevation = dp(10).toFloat()
        }
        bubble = v
        setBubbleState(bubbleState)
        val dm = resources.displayMetrics
        val lp = overlayParams(size, size).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.bubbleX.takeIf { it >= 0 } ?: (dm.widthPixels - size - dp(6))
            y = prefs.bubbleY.takeIf { it >= 0 } ?: (dm.heightPixels * 0.55f).toInt()
        }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false; v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).start(); true }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (Math.abs(dx) > dp(8) || Math.abs(dy) > dp(8)) moved = true
                    if (moved) { lp.x = startX + dx.toInt(); lp.y = startY + dy.toInt(); runCatching { wm.updateViewLayout(v, lp) } }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
                    if (moved) {
                        // Snap to the nearest side so the bubble never covers the middle of an app.
                        val w = resources.displayMetrics.widthPixels
                        lp.x = if (lp.x + size / 2 < w / 2) dp(4) else w - size - dp(4)
                        lp.y = lp.y.coerceIn(dp(60), resources.displayMetrics.heightPixels - size - dp(80))
                        runCatching { wm.updateViewLayout(v, lp) }
                        prefs.bubbleX = lp.x; prefs.bubbleY = lp.y
                    } else if (e.action == MotionEvent.ACTION_UP) {
                        startVoice() // starts a session, or ends the running one
                    }
                    true
                }
                else -> false
            }
        }
        runCatching { wm.addView(v, lp) }.onFailure { bubble = null }
    }

    /** The status "island" at the top: a title (what FreeFall understood), a status line, and one button. */
    private fun showIsland(title: String, text: String, button: String, onButton: () -> Unit) {
        islandAction = onButton
        if (island != null) {
            islandTitle?.text = title
            islandText?.text = text
            islandText?.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            islandButton?.text = button
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(8), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F20E1222")); cornerRadius = dp(22).toFloat()
                setStroke(dp(1), Color.parseColor("#334F8CFF"))
            }
            elevation = dp(12).toFloat()
        }
        val dot = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; colors = intArrayOf(blue, violet) }
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), 0, dp(6), 0) }
        val t1 = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 14f; maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            typeface = android.graphics.Typeface.DEFAULT_BOLD; this.text = title
        }
        val t2 = TextView(this).apply {
            setTextColor(Color.parseColor("#A9B3D6")); textSize = 12.5f; maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            this.text = text; visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }
        texts.addView(t1); texts.addView(t2)
        val btn = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 13f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply { setColor(Color.parseColor("#2A3155")); cornerRadius = dp(16).toFloat() }
            this.text = button
            setOnClickListener { islandAction?.invoke() }
        }
        box.addView(dot, LinearLayout.LayoutParams(dp(10), dp(10)))
        box.addView(texts, LinearLayout.LayoutParams(0, FrameLayout.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(btn)
        val lp = overlayParams((resources.displayMetrics.widthPixels * 0.94).toInt(), WindowManager.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(30)
        }
        runCatching {
            wm.addView(box, lp); island = box; islandTitle = t1; islandText = t2; islandButton = btn
            box.alpha = 0f; box.translationY = -dp(20).toFloat()
            box.animate().alpha(1f).translationY(0f).setDuration(180).start()
        }
    }

    private fun hideIsland() {
        island?.let { runCatching { wm.removeView(it) } }
        island = null; islandTitle = null; islandText = null; islandButton = null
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
