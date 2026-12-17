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
        "whatsapp" to listOf("whats app", "whatsup", "whats up", "what's app", "వాట్సాప్", "व्हाट्सएप", "வாட்ஸ்அப்"),
        "youtube" to listOf("you tube", "యూట్యూబ్", "यूट्यूब", "யூடியூப்"),
        "instagram" to listOf("insta", "insta gram", "instagram app", "ఇన్‌స్టాగ్రామ్", "ఇన్స్టాగ్రామ్", "ఇన్స్టా", "इंस्टाग्राम", "इंस्टा"),
        "facebook" to listOf("fb", "face book", "ఫేస్‌బుక్", "फेसबुक"),
        "telegram" to listOf("టెలిగ్రామ్", "टेलीग्राम"),
        "spotify" to listOf("స్పాటిఫై", "स्पॉटिफाई"),
        "phonepe" to listOf("phone pe", "phonepay", "phone pay", "ఫోన్ పే", "फोनपे"),
        "paytm" to listOf("pay tm", "पेटीएम"),
        "snapchat" to listOf("snap", "snap chat"),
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
        if (q.length < 3) return null
        apps.filter { it.norm.startsWith(q) || (it.norm.length >= 4 && q.startsWith(it.norm)) }.minByOrNull { it.norm.length }?.let { return it }
        return apps.filter { it.norm.contains(q) || it.pkg.contains(q.replace(" ", "")) }.minByOrNull { it.norm.length }
    }

    /**
     * v1 opened ANY app whose name appeared anywhere in the sentence ("call the phone shop" opened Phone,
     * "send my notes" opened Notes). That was a big part of "it does what it likes".
     * Now an app is opened early only when the command is literally "open X" / "X kholo" / "X ఓపెన్ చేయి"
     * and X matches an installed app exactly or by alias.
     */
    private val openVerbsBefore = listOf("open", "launch", "start", "go to", "show me", "kholo", "khol", "ఓపెన్", "తెరువు", "తెరవండి")
    private val openVerbsAfter = listOf("open", "kholo", "khol do", "kholiye", "chalao", "खोलो", "खोलें", "चलाओ", "ఓపెన్ చేయి", "ఓపెన్ చెయ్యి", "ఓపెన్ చేయండి", "తెరువు", "తెరవండి", "திற", "ఓపెన్")

    fun explicitOpen(ctx: Context, utterance: String): App? {
        val u = norm(utterance)
        if (u.isEmpty()) return null
        // Only the first clause: "open youtube and play lofi" -> "youtube".
        val firstClause = u.split(" and ", " then ", " aur ", " మరియు ", " तो ").first().trim()
        for (v in openVerbsBefore) {
            val nv = norm(v)
            if (firstClause.startsWith("$nv ")) {
                val name = firstClause.removePrefix("$nv ").removePrefix("the ").removeSuffix(" app").trim()
                findExact(ctx, name)?.let { return it }
            }
        }
        for (v in openVerbsAfter) {
            val nv = norm(v)
            if (firstClause.endsWith(" $nv")) {
                val name = firstClause.removeSuffix(" $nv").removeSuffix(" app").trim()
                findExact(ctx, name)?.let { return it }
            }
        }
        return null
    }

    /** "open Instagram" with nothing after it: the whole command is just opening that app. */
    fun explicitOpenOnly(ctx: Context, utterance: String): App? {
        val u = norm(utterance)
        val clauses = u.split(" and ", " then ", " aur ", " మరియు ", " तो ", " phir ", " fir ")
        if (clauses.size > 1) return null
        return explicitOpen(ctx, utterance)
    }

    /** Exact label or alias match only (no fuzzy guessing). */
    fun findExact(ctx: Context, name: String): App? {
        val q = norm(name)
        if (q.isEmpty()) return null
        val apps = all(ctx)
        apps.firstOrNull { it.norm == q }?.let { return it }
        aliases.entries.firstOrNull { (k, v) -> q == k || v.any { norm(it) == q } }?.let { (k, _) ->
            apps.firstOrNull { it.norm == k || it.norm.startsWith("$k ") || it.norm.endsWith(" $k") }?.let { return it }
        }
        return null
    }

    /** Closest installed app names, shown to the AI when it asks to open an app that isn't there. */
    fun suggestions(ctx: Context, name: String, max: Int = 6): List<String> {
        val q = norm(name)
        val apps = all(ctx)
        val words = q.split(' ').filter { it.length >= 3 }
        return apps.map { a ->
            val score = when {
                a.norm.contains(q) || q.contains(a.norm) -> 3
                words.any { a.norm.contains(it) } -> 2
                a.norm.firstOrNull() == q.firstOrNull() -> 1
                else -> 0
            }
            a to score
        }.filter { it.second > 0 }.sortedByDescending { it.second }.take(max).map { it.first.label }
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
