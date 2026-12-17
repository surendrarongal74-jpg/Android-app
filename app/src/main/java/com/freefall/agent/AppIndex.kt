package com.freefall.agent

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import java.text.Normalizer

/** Installed launchable apps, matched by name in any script (YouTube, యూట్యూబ్ via label, WhatsApp...). */
object AppIndex {
    data class App(val label: String, val pkg: String, val norm: String)

    @Volatile private var cache: List<App> = emptyList()
    @Volatile private var loadedAt = 0L

    // Spoken aliases that differ from the launcher label.
    private val aliases = mapOf(
        "whatsapp" to listOf("whats app", "వాట్సాప్", "व्हाट्सएप", "வாட்ஸ்அப்"),
        "youtube" to listOf("you tube", "యూట్యూబ్", "यूट्यूब", "யூடியூப்"),
        "instagram" to listOf("insta", "ఇన్‌స్టాగ్రామ్", "इंस्टाग्राम"),
        "chrome" to listOf("browser", "క్రోమ్", "क्रोम"),
        "maps" to listOf("google maps", "map", "మ్యాప్స్", "मैप्स"),
        "phone" to listOf("dialer", "call app"),
        "camera" to listOf("కెమెరా", "कैमरा"),
        "settings" to listOf("సెట్టింగ్స్", "सेटिंग्स"),
        "gmail" to listOf("mail", "email"),
    )

    fun all(ctx: Context): List<App> {
        if (cache.isNotEmpty() && System.currentTimeMillis() - loadedAt < 5 * 60_000) return cache
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val list = pm.queryIntentActivities(intent, 0).map {
            val label = it.loadLabel(pm).toString()
            App(label, it.activityInfo.packageName, norm(label))
        }.distinctBy { it.pkg }
        cache = list
        loadedAt = System.currentTimeMillis()
        return list
    }

    fun norm(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFKC).replace(Regex("[^\\p{L}\\p{M}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim()

    fun find(ctx: Context, name: String): App? {
        val q = norm(name)
        if (q.isEmpty()) return null
        val apps = all(ctx)
        apps.firstOrNull { it.norm == q }?.let { return it }
        aliases.entries.firstOrNull { (k, v) -> q == k || v.any { norm(it) == q } }?.let { (k, _) ->
            apps.firstOrNull { it.norm == k || it.norm.startsWith("$k ") || it.norm.endsWith(" $k") }?.let { return it }
        }
        apps.filter { it.norm.startsWith(q) || q.startsWith(it.norm) }.minByOrNull { it.norm.length }?.let { return it }
        return apps.filter { it.norm.contains(q) || it.pkg.contains(q.replace(" ", "")) }.minByOrNull { it.norm.length }
    }

    /** Stardive-style early action: spot an app named in a still-unfinished sentence. */
    fun mentionedIn(ctx: Context, utterance: String): App? {
        val u = " ${norm(utterance)} "
        val apps = all(ctx)
        aliases.forEach { (k, v) ->
            if ((listOf(k) + v).any { u.contains(" ${norm(it)} ") }) {
                apps.firstOrNull { it.norm == k || it.norm.startsWith("$k ") }?.let { return it }
            }
        }
        return apps.filter { it.norm.length >= 4 && u.contains(" ${it.norm} ") }.maxByOrNull { it.norm.length }
    }

    fun labelFor(ctx: Context, pkg: String): String = try {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (_: PackageManager.NameNotFoundException) { pkg } catch (_: Exception) { pkg }

    fun launch(ctx: Context, app: App): Boolean {
        val i = ctx.packageManager.getLaunchIntentForPackage(app.pkg) ?: return false
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try { ctx.startActivity(i); true } catch (_: Exception) { false }
    }
}
