package com.freefall.agent

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle

/** Invisible activity that owns the microphone just long enough to hear one command. */
class ListenActivity : Activity() {

    companion object {
        @Volatile var pending: Voice.Listener? = null
        @Volatile var current: ListenActivity? = null
    }

    private lateinit var voice: Voice
    private var delivered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = this
        voice = Voice(this, Prefs(this))
        val target = pending
        if (target == null) { finish(); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            target.onError("Allow the microphone in FreeFall first")
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish(); return
        }
        voice.listen(object : Voice.Listener {
            override fun onPartial(text: String) { pending?.onPartial(text) }
            override fun onLevel(rms: Float) { pending?.onLevel(rms) }
            override fun onAlternatives(alts: List<String>) { pending?.onAlternatives(alts) }
            override fun onFinal(text: String) = deliver { it.onFinal(text) }
            override fun onError(message: String) = deliver { it.onError(message) }
        })
    }

    private fun deliver(block: (Voice.Listener) -> Unit) {
        if (delivered) return
        delivered = true
        val l = pending
        pending = null
        finish()
        overridePendingTransition(0, 0)
        l?.let(block)
    }

    override fun onDestroy() {
        if (!delivered) { delivered = true; pending?.onError("Cancelled"); pending = null }
        voice.stopListening()
        if (current === this) current = null
        super.onDestroy()
    }
}
