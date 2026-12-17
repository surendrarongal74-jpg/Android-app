package com.freefall.agent

import android.content.Context
import android.content.SharedPreferences

/** Small typed wrapper over SharedPreferences. Optional keys never leave the phone except to their own provider. */
class Prefs(ctx: Context) {
    private val sp: SharedPreferences = ctx.applicationContext.getSharedPreferences("freefall", Context.MODE_PRIVATE)

    /** BCP-47 tag such as "te-IN", or "" for the phone's own language. */
    var language: String
        get() = sp.getString("language", "") ?: ""
        set(v) = sp.edit().putString("language", v).apply()

    var speakResults: Boolean
        get() = sp.getBoolean("speak", true)
        set(v) = sp.edit().putBoolean("speak", v).apply()

    var confirmRisky: Boolean
        get() = sp.getBoolean("confirm_risky", true)
        set(v) = sp.edit().putBoolean("confirm_risky", v).apply()

    /** Keep listening after each task until switched off (hands-free session). */
    var continuous: Boolean
        get() = sp.getBoolean("continuous", true)
        set(v) = sp.edit().putBoolean("continuous", v).apply()

    var showBubble: Boolean
        get() = sp.getBoolean("bubble", true)
        set(v) = sp.edit().putBoolean("bubble", v).apply()

    var bubbleX: Int
        get() = sp.getInt("bubble_x", -1)
        set(v) = sp.edit().putInt("bubble_x", v).apply()

    var bubbleY: Int
        get() = sp.getInt("bubble_y", -1)
        set(v) = sp.edit().putInt("bubble_y", v).apply()

    var onboarded: Boolean
        get() = sp.getBoolean("onboarded", false)
        set(v) = sp.edit().putBoolean("onboarded", v).apply()

    fun key(provider: String): String = sp.getString("key_$provider", "")?.trim() ?: ""
    fun setKey(provider: String, value: String) = sp.edit().putString("key_$provider", value.trim()).apply()

    /** Custom OpenAI-compatible endpoint, e.g. your own FreeLLMAPI server: http://192.168.1.5:3001/v1 */
    var customUrl: String
        get() = sp.getString("custom_url", "")?.trim() ?: ""
        set(v) = sp.edit().putString("custom_url", v.trim()).apply()

    var customModel: String
        get() = sp.getString("custom_model", "auto")?.trim()?.ifEmpty { "auto" } ?: "auto"
        set(v) = sp.edit().putString("custom_model", v.trim()).apply()

    // Router learning: smoothed latency (ms) and success score per route, persisted so the fastest route wins from the first command.
    fun latency(route: String): Float = sp.getFloat("lat_$route", 2500f)
    fun score(route: String): Float = sp.getFloat("ok_$route", 0.8f)
    fun learn(route: String, ms: Long, ok: Boolean) {
        val lat = if (ok) latency(route) * 0.6f + ms * 0.4f else latency(route)
        val sc = score(route) * 0.7f + (if (ok) 0.3f else 0f)
        sp.edit().putFloat("lat_$route", lat).putFloat("ok_$route", sc).apply()
    }

    // Recent commands with what FreeFall understood, what it did and the result (newest first, max 15).
    data class Run(val goal: String, val understood: String, val result: String, val at: Long, val steps: List<String>)

    fun runs(): List<Run> = try {
        val arr = org.json.JSONArray(sp.getString("runs", "[]"))
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val st = o.optJSONArray("steps")
            Run(o.optString("goal"), o.optString("understood"), o.optString("result"), o.optLong("at"),
                if (st == null) emptyList() else (0 until st.length()).map { st.optString(it) })
        }
    } catch (_: Exception) { emptyList() }

    fun addRun(r: Run) {
        val list = listOf(r) + runs()
        val arr = org.json.JSONArray()
        list.take(15).forEach {
            arr.put(org.json.JSONObject().put("goal", it.goal).put("understood", it.understood).put("result", it.result)
                .put("at", it.at).put("steps", org.json.JSONArray(it.steps.takeLast(40))))
        }
        sp.edit().putString("runs", arr.toString()).apply()
    }

    fun clearRuns() = sp.edit().remove("runs").apply()

    fun resetLearning() {
        val e = sp.edit()
        sp.all.keys.filter { it.startsWith("lat_") || it.startsWith("ok_") }.forEach { e.remove(it) }
        e.apply()
    }
}
