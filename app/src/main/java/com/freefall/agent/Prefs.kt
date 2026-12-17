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

    var showBubble: Boolean
        get() = sp.getBoolean("bubble", true)
        set(v) = sp.edit().putBoolean("bubble", v).apply()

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
}
