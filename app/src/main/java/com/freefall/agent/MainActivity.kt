package com.freefall.agent

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var statusText: TextView
    private lateinit var accessBtn: Button
    private lateinit var micBtn: Button

    private val bg = Color.parseColor("#0B1026")
    private val card = Color.parseColor("#151C3B")
    private val accent = Color.parseColor("#3DA9FC")
    private val muted = Color.parseColor("#9AA6C9")

    /** Languages offered for voice; "" follows the phone. Any BCP-47 tag the recognizer supports also works. */
    private val languages = listOf(
        "" to "Phone language", "en-IN" to "English (India)", "en-US" to "English (US)", "te-IN" to "తెలుగు Telugu",
        "hi-IN" to "हिन्दी Hindi", "ta-IN" to "தமிழ் Tamil", "kn-IN" to "ಕನ್ನಡ Kannada", "ml-IN" to "മലയാളം Malayalam",
        "mr-IN" to "मराठी Marathi", "bn-IN" to "বাংলা Bengali", "gu-IN" to "ગુજરાતી Gujarati", "pa-IN" to "ਪੰਜਾਬੀ Punjabi",
        "ur-IN" to "اردو Urdu", "or-IN" to "ଓଡ଼ିଆ Odia", "es-ES" to "Español", "fr-FR" to "Français", "de-DE" to "Deutsch",
        "pt-BR" to "Português", "it-IT" to "Italiano", "ru-RU" to "Русский", "ar-SA" to "العربية", "tr-TR" to "Türkçe",
        "id-ID" to "Bahasa Indonesia", "vi-VN" to "Tiếng Việt", "th-TH" to "ไทย", "zh-CN" to "中文", "ja-JP" to "日本語", "ko-KR" to "한국어",
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        setContentView(buildUi())
        handleAssist(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleAssist(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /** Set FreeFall as the phone's assistant (long-press home / power) to start talking from anywhere. */
    private fun handleAssist(i: Intent?) {
        if (i?.action == Intent.ACTION_ASSIST) {
            val s = AgentService.instance
            if (s != null && hasMic()) { moveTaskToBack(true); s.startVoice() }
        }
    }

    private fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun refreshStatus() {
        val on = AgentService.running
        val mic = hasMic()
        accessBtn.text = if (on) "✓ Phone control is on" else "Turn on phone control"
        accessBtn.alpha = if (on) 0.6f else 1f
        statusText.text = when {
            !on -> "Step 1: turn on phone control (Accessibility → FreeFall)."
            !mic -> "Step 2: allow the microphone."
            else -> "Ready. Tap 🪂 anywhere and speak in any language."
        }
        micBtn.isEnabled = on
    }

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun rounded(color: Int, radius: Int = 18) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    private fun label(t: String, size: Float = 14f, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun button(t: String, primary: Boolean = true, onClick: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 15f
        setTextColor(if (primary) Color.WHITE else accent)
        background = rounded(if (primary) accent else card, 24)
        setPadding(dp(16), dp(12), dp(16), dp(12))
        setOnClickListener { onClick() }
    }

    private fun input(hint: String, value: String, secret: Boolean = false) = EditText(this).apply {
        this.hint = hint; setText(value); textSize = 14f
        setTextColor(Color.WHITE); setHintTextColor(muted)
        background = rounded(Color.parseColor("#0E1430"), 12)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        isSingleLine = true
        inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
    }

    private fun section(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(card)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        views.forEach { addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }) }
    }

    private fun switch(t: String, value: Boolean, onChange: (Boolean) -> Unit) = Switch(this).apply {
        text = t; isChecked = value; setTextColor(Color.WHITE); textSize = 14f
        setOnCheckedChangeListener { _, b -> onChange(b) }
    }

    private fun buildUi(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(28), dp(18), dp(40))
        }
        fun add(v: View, top: Int = 14) = col.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) })

        add(label("🪂 FreeFall", 30f, Color.WHITE, true), 0)
        add(label("Say it. Your phone does it, at free-fall speed. Free AI, no API key.", 15f, muted), 2)

        statusText = label("", 15f, accent, true)
        accessBtn = button("Turn on phone control") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this, "Find FreeFall in the list and switch it on", Toast.LENGTH_LONG).show()
        }
        val micPerm = button("Allow microphone", primary = false) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 7)
        }
        add(section(statusText, accessBtn, micPerm))

        micBtn = button("🎙  Tap and speak") {
            if (!hasMic()) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 7); return@button }
            AgentService.instance?.let { moveTaskToBack(true); it.startVoice() }
        }.apply { textSize = 20f; setPadding(dp(16), dp(22), dp(16), dp(22)) }
        add(micBtn)

        val cmd = input("…or type a command, e.g. open YouTube and play lofi", "").apply {
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val go = button("Run", primary = false) {
            val t = cmd.text.toString().trim()
            val s = AgentService.instance
            if (t.isEmpty() || s == null) return@button
            moveTaskToBack(true)
            AppIndex.mentionedIn(this, t)?.let { AppIndex.launch(this, it) }
            s.runGoal(t)
        }
        add(section(label("Type instead", 13f, muted), cmd, go))

        // Language
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, languages.map { it.second })
            setSelection(languages.indexOfFirst { it.first == prefs.language }.coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    prefs.language = languages[pos].first
                    (v as? TextView)?.setTextColor(Color.WHITE)
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        add(section(
            label("Voice language", 13f, muted), spinner,
            switch("Speak results out loud", prefs.speakResults) { prefs.speakResults = it },
            switch("3-second countdown before send / pay / delete", prefs.confirmRisky) { prefs.confirmRisky = it },
            switch("Floating 🪂 button over all apps", prefs.showBubble) { prefs.showBubble = it; AgentService.instance?.setBubbleVisible(it) },
        ))

        // AI
        val keyFields = LlmRouter.KEY_PROVIDERS.map { (id, name) -> id to input("$name — optional", prefs.key(id), secret = true) }
        val customUrl = input("Your FreeLLMAPI server, e.g. http://192.168.1.5:3001/v1", prefs.customUrl)
        val customKey = input("FreeLLMAPI key (freellmapi-…)", prefs.key("custom"), secret = true)
        val customModel = input("Model (auto)", prefs.customModel)
        val testOut = label("", 13f, muted)
        val save = button("Save") {
            keyFields.forEach { (id, f) -> prefs.setKey(id, f.text.toString()) }
            prefs.customUrl = customUrl.text.toString()
            prefs.setKey("custom", customKey.text.toString())
            prefs.customModel = customModel.text.toString()
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
        }
        val test = button("Test AI speed", primary = false) {
            testOut.text = "Racing free AI routes…"
            scope.launch {
                val t0 = System.currentTimeMillis()
                val msg = JSONArray().put(JSONObject().put("role", "user").put("content", "Reply with exactly: ready"))
                testOut.text = try {
                    val (reply, route) = withContext(Dispatchers.IO) { LlmRouter(prefs).chat(msg) }
                    "✓ ${route.model} answered in ${System.currentTimeMillis() - t0} ms: \"${reply.take(40)}\""
                } catch (e: Exception) { "✗ ${e.message}" }
            }
        }
        add(section(
            label("AI brain", 16f, Color.WHITE, true),
            label("Works out of the box with a keyless pool of free models (Kilo Gateway, OVHcloud, LLM7). They're raced, the fastest answer wins, and rate-limited ones are skipped automatically.", 13f, muted),
            test, testOut,
            label("Optional: add free keys for more speed and capacity. Keys stay on this phone.", 13f, muted),
            *keyFields.map { it.second }.toTypedArray(),
            label("Optional: your own FreeLLMAPI server (87 free providers behind one key)", 13f, muted),
            customUrl, customKey, customModel, save,
        ))

        add(label("Tip: set FreeFall as your Digital assistant app (Settings → Apps → Default apps) and long-press Home to talk.", 12f, muted))
        add(label("Free keyless routes may log prompts. Don't dictate passwords or card numbers.", 12f, muted), 4)

        return ScrollView(this).apply {
            setBackgroundColor(bg)
            isFillViewport = true
            addView(col)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshStatus()
    }
}
