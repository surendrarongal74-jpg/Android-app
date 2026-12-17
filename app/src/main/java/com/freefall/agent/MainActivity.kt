package com.freefall.agent

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/**
 * FreeFall home screen, redesigned:
 * - A setup checklist that only shows what's still missing, then gets out of the way.
 * - One big mic button, a type-a-command bar and example chips.
 * - "Recent" shows what FreeFall understood, every step it took and the result; tap to run again.
 * - Voice and safety settings up front; the AI settings tucked into an Advanced section.
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var setupCard: LinearLayout
    private lateinit var stepAccess: View
    private lateinit var stepMic: View
    private lateinit var statusPill: TextView
    private lateinit var micBtn: TextView
    private lateinit var micHint: TextView
    private lateinit var cmdInput: EditText
    private lateinit var recentList: LinearLayout
    private lateinit var advanced: LinearLayout

    // Palette
    private val bg = Color.parseColor("#080B18")
    private val surface = Color.parseColor("#11162B")
    private val surface2 = Color.parseColor("#1A2140")
    private val stroke = Color.parseColor("#232B4F")
    private val blue = Color.parseColor("#4F8CFF")
    private val violet = Color.parseColor("#7B5CFF")
    private val green = Color.parseColor("#2ED3A0")
    private val amber = Color.parseColor("#FFB547")
    private val red = Color.parseColor("#FF5A6A")
    private val ink = Color.parseColor("#F3F5FF")
    private val muted = Color.parseColor("#8E98BD")

    /** Languages offered for voice; "" follows the phone. */
    private val languages = listOf(
        "" to "Phone language", "en-IN" to "English (India)", "en-US" to "English (US)", "te-IN" to "తెలుగు Telugu",
        "hi-IN" to "हिन्दी Hindi", "ta-IN" to "தமிழ் Tamil", "kn-IN" to "ಕನ್ನಡ Kannada", "ml-IN" to "മലയാളം Malayalam",
        "mr-IN" to "मराठी Marathi", "bn-IN" to "বাংলা Bengali", "gu-IN" to "ગુજરાતી Gujarati", "pa-IN" to "ਪੰਜਾਬੀ Punjabi",
        "ur-IN" to "اردو Urdu", "or-IN" to "ଓଡ଼ିଆ Odia", "es-ES" to "Español", "fr-FR" to "Français", "de-DE" to "Deutsch",
        "pt-BR" to "Português", "it-IT" to "Italiano", "ru-RU" to "Русский", "ar-SA" to "العربية", "tr-TR" to "Türkçe",
        "id-ID" to "Bahasa Indonesia", "vi-VN" to "Tiếng Việt", "th-TH" to "ไทย", "zh-CN" to "中文", "ja-JP" to "日本語", "ko-KR" to "한국어",
    )

    private val examples = listOf(
        "Open Instagram",
        "Open YouTube and search lofi music",
        "Turn on Wi-Fi",
        "Set an alarm for 6 am",
        "Open WhatsApp and message Amma: I'll be late",
        "Search Google for weather in Vijayawada",
        "Open Settings and turn on dark mode",
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        setContentView(buildUi())
        if (savedInstanceState == null) handleAssist(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleAssist(intent)
    }

    override fun onResume() {
        super.onResume()
        AgentService.runsChanged = { runOnUiThread { renderRecent() } }
        refreshStatus()
        renderRecent()
    }

    override fun onPause() {
        AgentService.runsChanged = null
        super.onPause()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Long-press Home / power (when FreeFall is the assistant app) starts listening.
     * The intent is consumed so a rotation or returning to the app never starts it a second time
     * (v1 could re-run the last command this way).
     */
    private fun handleAssist(i: Intent?) {
        if (i?.action != Intent.ACTION_ASSIST) return
        setIntent(Intent(this, MainActivity::class.java))
        val s = AgentService.instance
        if (s != null && hasMic()) { moveTaskToBack(true); s.startVoice() }
    }

    private fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun refreshStatus() {
        val on = AgentService.running
        val mic = hasMic()
        setStep(stepAccess, on)
        setStep(stepMic, mic)
        setupCard.visibility = if (on && mic) View.GONE else View.VISIBLE
        val ready = on && mic
        statusPill.text = if (ready) "● Ready" else "● Setup needed"
        statusPill.setTextColor(if (ready) green else amber)
        micBtn.alpha = if (ready) 1f else 0.45f
        micHint.text = if (ready) if (prefs.continuous) "Tap once and keep talking: FreeFall does each task and listens for the next.\nTap 🪂 again or say “stop” to turn it off." else "Tap and speak in any language.\nOr tap the 🪂 bubble from any app." else "Finish the 2 setup steps above to start."
    }

    private fun runCommand(t: String) {
        val cmd = t.trim()
        if (cmd.isEmpty()) return
        val s = AgentService.instance
        if (s == null) { toast("Turn on phone control first"); return }
        hideKeyboard()
        cmdInput.setText("")
        moveTaskToBack(true)
        s.runGoal(cmd)
    }

    private fun startMic() {
        if (!AgentService.running) { openAccessibility(); return }
        if (!hasMic()) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 7); return }
        AgentService.instance?.let { s ->
            if (s.sessionActive) { s.endSession(); return }
            moveTaskToBack(true); s.startVoice()
        }
    }

    private fun openAccessibility() {
        if (!prefs.onboarded) {
            AlertDialog.Builder(this)
                .setTitle("Allow phone control")
                .setMessage("FreeFall reads the screen and taps for you only after you give a command.\n\nOn the next screen: Installed apps → FreeFall → turn it On → Allow.\n\nIf Android says it's a restricted setting: open Settings → Apps → FreeFall → ⋮ → Allow restricted settings, then try again.")
                .setPositiveButton("Open settings") { _, _ ->
                    prefs.onboarded = true
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                .setNegativeButton("Not now", null)
                .show()
        } else {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            toast("Find FreeFall and switch it on")
        }
    }

    // ------------------------------------------------------------------ building blocks

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
    private fun dpf(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private fun rounded(color: Int, radius: Int = 20, strokeColor: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
        strokeColor?.let { setStroke(dp(1), it) }
    }

    private fun gradient(radius: Int, vararg colors: Int) = GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply {
        cornerRadius = dp(radius).toFloat()
    }

    private fun label(t: String, size: Float = 14f, color: Int = ink, bold: Boolean = false) = TextView(this).apply {
        this.text = t; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setLineSpacing(dpf(2f), 1f)
    }

    private fun pillButton(t: String, primary: Boolean = true, onClick: () -> Unit) = TextView(this).apply {
        this.text = t; textSize = 14f; gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setTextColor(if (primary) Color.WHITE else blue)
        background = if (primary) gradient(22, blue, violet) else rounded(surface2, 22, stroke)
        setPadding(dp(18), dp(12), dp(18), dp(12))
        isClickable = true; isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun input(hint: String, value: String, secret: Boolean = false) = EditText(this).apply {
        this.hint = hint; setText(value); textSize = 14f
        setTextColor(ink); setHintTextColor(muted)
        background = rounded(Color.parseColor("#0B1022"), 14, stroke)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        isSingleLine = true
        inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
    }

    private fun card(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(surface, 22, stroke)
        setPadding(dp(18), dp(16), dp(18), dp(18))
        views.forEach { addView(it, lp(top = 8)) }
    }

    private fun lp(top: Int = 0, w: Int = ViewGroup.LayoutParams.MATCH_PARENT) =
        LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }

    private fun switchRow(t: String, sub: String, value: Boolean, onChange: (Boolean) -> Unit): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, dp(6)) }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(label(t, 15f, ink))
        col.addView(label(sub, 12.5f, muted))
        val sw = Switch(this).apply { isChecked = value; setOnCheckedChangeListener { _, b -> onChange(b) } }
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(sw)
        row.setOnClickListener { sw.toggle() }
        return row
    }

    private fun stepRow(num: String, title: String, sub: String, action: String, onClick: () -> Unit): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
        val badge = TextView(this).apply {
            this.text = num; gravity = Gravity.CENTER; textSize = 14f; setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD; background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(surface2) }
            tag = "badge"
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, dp(8), 0) }
        col.addView(label(title, 15f, ink, true))
        col.addView(label(sub, 12.5f, muted))
        val btn = pillButton(action, primary = true, onClick = onClick).apply { textSize = 13f; setPadding(dp(14), dp(8), dp(14), dp(8)); tag = "btn" }
        row.addView(badge, LinearLayout.LayoutParams(dp(30), dp(30)))
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(btn)
        return row
    }

    private fun setStep(row: View, ok: Boolean) {
        val badge = row.findViewWithTag<TextView>("badge")
        val btn = row.findViewWithTag<TextView>("btn")
        (badge.background as GradientDrawable).setColor(if (ok) green else surface2)
        if (ok) badge.text = "✓"
        btn.visibility = if (ok) View.GONE else View.VISIBLE
    }

    private fun chip(t: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = t; textSize = 13f; setTextColor(ink)
        background = rounded(surface2, 18, stroke)
        setPadding(dp(14), dp(9), dp(14), dp(9))
        setOnClickListener { onClick() }
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    private fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
            ?.hideSoftInputFromWindow(cmdInput.windowToken, 0)
    }

    // ------------------------------------------------------------------ screen

    private fun buildUi(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(48))
        }
        fun add(v: View, top: Int = 16) = col.addView(v, lp(top))

        // Header
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val logo = TextView(this).apply {
            this.text = "🪂"; textSize = 22f; gravity = Gravity.CENTER
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(blue, violet)).apply { cornerRadius = dp(14).toFloat() }
        }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
        titles.addView(label("FreeFall", 24f, ink, true))
        titles.addView(label("Say it. Your phone does it.", 13f, muted))
        statusPill = TextView(this).apply {
            textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD
            background = rounded(surface2, 14, stroke); setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        header.addView(logo, LinearLayout.LayoutParams(dp(46), dp(46)))
        header.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(statusPill)
        add(header, 0)

        // Setup checklist (only while something is missing)
        stepAccess = stepRow("1", "Phone control", "Lets FreeFall tap and type for you", "Turn on") { openAccessibility() }
        stepMic = stepRow("2", "Microphone", "So you can speak commands", "Allow") {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 7)
        }
        setupCard = card(label("Get started", 17f, ink, true), stepAccess, stepMic)
        add(setupCard, 20)

        // Hero mic
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            background = rounded(surface, 26, stroke)
            setPadding(dp(18), dp(26), dp(18), dp(22))
        }
        val ring = FrameLayout(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#1A4F8CFF")) }
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        micBtn = TextView(this).apply {
            this.text = "🎙"; textSize = 46f; gravity = Gravity.CENTER
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(blue, violet)).apply { shape = GradientDrawable.OVAL }
            elevation = dp(8).toFloat()
            contentDescription = "Tap and speak"
            setOnClickListener {
                animate().scaleX(0.94f).scaleY(0.94f).setDuration(80).withEndAction { animate().scaleX(1f).scaleY(1f).setDuration(80).start() }.start()
                startMic()
            }
        }
        ring.addView(micBtn, FrameLayout.LayoutParams(dp(128), dp(128)))
        hero.addView(ring, LinearLayout.LayoutParams(dp(152), dp(152)))
        micHint = label("", 14f, muted).apply { gravity = Gravity.CENTER }
        hero.addView(micHint, lp(14))

        // Type bar
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = rounded(Color.parseColor("#0B1022"), 24, stroke)
            setPadding(dp(14), dp(4), dp(4), dp(4))
        }
        cmdInput = EditText(this).apply {
            hint = "Type a command…"; textSize = 15f; setTextColor(ink); setHintTextColor(muted)
            background = null; isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { v, id, _ -> if (id == EditorInfo.IME_ACTION_GO) { runCommand(v.text.toString()); true } else false }
        }
        val go = TextView(this).apply {
            this.text = "➤"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(blue, violet)).apply { shape = GradientDrawable.OVAL }
            contentDescription = "Run"
            setOnClickListener { runCommand(cmdInput.text.toString()) }
        }
        bar.addView(cmdInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(go, LinearLayout.LayoutParams(dp(44), dp(44)))
        hero.addView(bar, lp(18))

        // Example chips
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        examples.forEach { e ->
            chips.addView(chip(e) { cmdInput.setText(e); cmdInput.setSelection(e.length); cmdInput.requestFocus() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
        }
        val chipScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) }
        hero.addView(label("Try", 12.5f, muted), lp(16))
        hero.addView(chipScroll, lp(6))
        add(hero, 18)

        // Recent
        recentList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val recentHead = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        recentHead.addView(label("Recent", 17f, ink, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        recentHead.addView(label("Clear", 13f, blue).apply { setPadding(dp(8), dp(4), 0, dp(4)); setOnClickListener { prefs.clearRuns(); renderRecent() } })
        add(card(recentHead, recentList), 18)

        // Voice & safety
        val spinner = Spinner(this).apply {
            adapter = object : ArrayAdapter<String>(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, languages.map { it.second }) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                    (super.getView(position, convertView, parent) as TextView).apply { setTextColor(ink); textSize = 15f }
            }
            background = rounded(Color.parseColor("#0B1022"), 14, stroke)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setSelection(languages.indexOfFirst { it.first == prefs.language }.coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { prefs.language = languages[pos].first }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        add(card(
            label("Voice & safety", 17f, ink, true),
            label("Speech language", 13f, muted), spinner,
            switchRow("Keep listening", "After each task FreeFall listens for the next one, until you tap 🪂 or say “stop”", prefs.continuous) { prefs.continuous = it },
            switchRow("Speak results", "Reads the result out loud", prefs.speakResults) { prefs.speakResults = it },
            switchRow("Countdown before risky taps", "3 seconds to cancel send, pay, delete, call", prefs.confirmRisky) { prefs.confirmRisky = it },
            switchRow("Floating 🪂 bubble", "Start FreeFall from any app", prefs.showBubble) { prefs.showBubble = it; AgentService.instance?.setBubbleVisible(it) },
        ), 18)

        // Advanced (AI)
        advanced = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val keyFields = LlmRouter.KEY_PROVIDERS.map { (id, name) -> id to input("$name — optional", prefs.key(id), secret = true) }
        val customUrl = input("Own FreeLLMAPI server, e.g. http://192.168.1.5:3001/v1", prefs.customUrl)
        val customKey = input("Server key (freellmapi-…)", prefs.key("custom"), secret = true)
        val customModel = input("Model (auto)", prefs.customModel)
        val testOut = label("", 13f, muted)
        val save = pillButton("Save keys") {
            keyFields.forEach { (id, f) -> prefs.setKey(id, f.text.toString()) }
            prefs.customUrl = customUrl.text.toString()
            prefs.setKey("custom", customKey.text.toString())
            prefs.customModel = customModel.text.toString()
            toast("Saved")
        }
        val test = pillButton("Test AI", primary = false) {
            testOut.text = "Asking the free AI pool…"
            scope.launch {
                val t0 = System.currentTimeMillis()
                val msg = JSONArray().put(JSONObject().put("role", "user").put("content", "Reply with exactly: ready"))
                testOut.text = try {
                    val (reply, route) = withContext(Dispatchers.IO) { LlmRouter(prefs).chat(msg) }
                    "✓ ${route.model} answered in ${System.currentTimeMillis() - t0} ms: \"${reply.take(40)}\""
                } catch (e: Exception) { "✗ ${e.message}" }
            }
        }
        val reset = pillButton("Reset AI speed learning", primary = false) { prefs.resetLearning(); toast("Reset") }
        listOf<View>(
            label("Works without any key using a pool of free models. Stronger models are tried first and the same model handles a whole command.", 13f, muted),
            test, testOut,
            label("Optional free keys (more speed and capacity). Keys stay on this phone.", 13f, muted),
            *keyFields.map { it.second }.toTypedArray(),
            label("Optional: your own FreeLLMAPI server", 13f, muted),
            customUrl, customKey, customModel, save, reset,
        ).forEach { advanced.addView(it, lp(8)) }
        val advHead = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val chevron = label("Show ▾", 13f, blue)
        advHead.addView(label("AI settings", 17f, ink, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        advHead.addView(chevron)
        advHead.setOnClickListener {
            val show = advanced.visibility != View.VISIBLE
            advanced.visibility = if (show) View.VISIBLE else View.GONE
            chevron.text = if (show) "Hide ▴" else "Show ▾"
        }
        add(card(advHead, advanced), 18)

        add(label("Tip: make FreeFall your Digital assistant app (Settings → Apps → Default apps → Digital assistant) and long-press Home to talk.", 12.5f, muted), 18)
        add(label("Free AI routes may log prompts. Don't dictate passwords or card numbers.", 12.5f, muted), 6)
        add(label("FreeFall ${versionName()}", 12f, Color.parseColor("#59628A")).apply { gravity = Gravity.CENTER }, 14)

        return ScrollView(this).apply {
            setBackgroundColor(bg)
            isFillViewport = true
            addView(col)
        }
    }

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (_: Exception) { "" }

    private fun renderRecent() {
        if (!::recentList.isInitialized) return
        recentList.removeAllViews()
        val runs = prefs.runs()
        if (runs.isEmpty()) {
            recentList.addView(label("Your commands will appear here, with every step FreeFall took.", 13f, muted), lp(6))
            return
        }
        runs.take(6).forEach { r ->
            val ok = !r.result.startsWith("I stopped") && !r.result.startsWith("Stopped") && !r.result.startsWith("No free AI") && !r.result.startsWith("Something went wrong")
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(surface2, 16)
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            top.addView(label(if (ok) "✓" else "!", 14f, if (ok) green else amber, true), LinearLayout.LayoutParams(dp(20), ViewGroup.LayoutParams.WRAP_CONTENT))
            top.addView(label(r.goal, 14.5f, ink, true).apply { maxLines = 2 }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            top.addView(label(DateUtils.getRelativeTimeSpanString(r.at).toString(), 11.5f, muted))
            item.addView(top)
            if (r.understood.isNotBlank() && r.understood != r.goal) item.addView(label("Understood: ${r.understood}", 12.5f, muted).apply { maxLines = 2 }, lp(4))
            item.addView(label(r.result, 13f, if (ok) ink else amber).apply { maxLines = 3 }, lp(4))
            val steps = label(r.steps.joinToString("\n") { "• $it" }, 12f, muted).apply { visibility = View.GONE }
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            actions.addView(label("Run again", 13f, blue, true).apply { setPadding(0, dp(6), dp(18), 0); setOnClickListener { runCommand(r.goal) } })
            if (r.steps.isNotEmpty()) actions.addView(label("Steps (${r.steps.size})", 13f, blue).apply {
                setPadding(0, dp(6), 0, 0)
                setOnClickListener { steps.visibility = if (steps.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
            })
            item.addView(actions)
            item.addView(steps, lp(6))
            recentList.addView(item, lp(8))
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7 && grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            // Permanently denied: send them to the app's settings page.
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            toast("Permissions → Microphone → Allow")
        }
        refreshStatus()
    }
}
