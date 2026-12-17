package com.freefall.agent

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The FreeLLMAPI idea, built into the phone: many free OpenAI-compatible routes behind one call.
 * - Keyless routes work out of the box (no sign-up, no API key).
 * - Optional free keys (Groq, Gemini, OpenRouter, Cerebras) or your own FreeLLMAPI server add capacity.
 * - Routes are raced ("hedged"): the fastest healthy route answers, slow or rate-limited ones are skipped,
 *   and the router learns which routes are fastest on your network.
 */
class LlmRouter(private val prefs: Prefs) {

    data class Route(
        val id: String,
        val baseUrl: String,
        val model: String,
        val keyProvider: String? = null,   // null = keyless
        val maxTokens: Int = 220,
        val reasoning: Boolean = false,
    )

    class AllRoutesFailed(msg: String) : Exception(msg)

    private val http = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val cooldownUntil = ConcurrentHashMap<String, Long>()

    companion object {
        const val KILO = "https://api.kilo.ai/api/gateway"
        const val OVH = "https://oai.endpoints.kepler.ai.cloud.ovh.net/v1"
        const val LLM7 = "https://api.llm7.io/v1"

        /** Keyless pool, model ids as verified by the freellmpool catalog (Dec 2026). */
        val KEYLESS = listOf(
            Route("kilo-solar", KILO, "upstage/solar-mini-4-5-free"),
            Route("kilo-nemo-vl", KILO, "nvidia/nemotron-3.5-super-vl:free"),
            Route("kilo-glm", KILO, "z-ai/glm-5.3:free", maxTokens = 900, reasoning = true),
            Route("kilo-ultra", KILO, "nvidia/nemotron-3-ultra-550b-a55b:free", maxTokens = 600),
            Route("kilo-flint", KILO, "recursive/flint-v1.1:free"),
            Route("kilo-free", KILO, "openrouter/free", maxTokens = 600),
            Route("ovh-llama70", OVH, "Meta-Llama-3_3-70B-Instruct"),
            Route("ovh-qwen27", OVH, "Qwen3.6-27B", maxTokens = 700, reasoning = true),
            Route("ovh-mistral", OVH, "Mistral-Small-3.2-24B-Instruct-2506"),
            Route("ovh-gptoss", OVH, "gpt-oss-120b", maxTokens = 800, reasoning = true),
            Route("llm7-fast", LLM7, "fast"),
            Route("llm7-default", LLM7, "default"),
        )

        /** Free-tier routes that switch on when you paste a free key in Settings. */
        val KEYED = listOf(
            Route("groq-oss120", "https://api.groq.com/openai/v1", "openai/gpt-oss-120b", "groq", 800, true),
            Route("groq-oss20", "https://api.groq.com/openai/v1", "openai/gpt-oss-20b", "groq", 700, true),
            Route("gemini-lite", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3.5-flash-lite", "gemini"),
            Route("gemini-flash", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3.5-flash", "gemini", 600),
            Route("cerebras-oss", "https://api.cerebras.ai/v1", "gpt-oss-120b", "cerebras", 800, true),
            Route("or-gemma31", "https://openrouter.ai/api/v1", "google/gemma-4-31b-it:free", "openrouter"),
            Route("or-gemma26", "https://openrouter.ai/api/v1", "google/gemma-4-26b-a4b-it:free", "openrouter"),
        )

        val KEY_PROVIDERS = listOf(
            "groq" to "Groq (console.groq.com/keys)",
            "gemini" to "Google Gemini (aistudio.google.com/apikey)",
            "openrouter" to "OpenRouter (openrouter.ai/keys)",
            "cerebras" to "Cerebras (cloud.cerebras.ai)",
        )
    }

    /** Healthy routes, best first: your own server, then keyed, then keyless, each ordered by learned speed x reliability. */
    fun routes(): List<Route> {
        val now = System.currentTimeMillis()
        val list = mutableListOf<Route>()
        if (prefs.customUrl.isNotEmpty()) {
            list += Route("custom", prefs.customUrl.trimEnd('/'), prefs.customModel, "custom", 700)
        }
        list += KEYED.filter { prefs.key(it.keyProvider!!).isNotEmpty() }
        list += KEYLESS
        return list
            .filter { (cooldownUntil[it.id] ?: 0L) < now }
            .sortedBy { r ->
                val bias = when {
                    r.id == "custom" -> 0.5f
                    r.keyProvider != null -> 0.8f
                    else -> 1f
                }
                prefs.latency(r.id) / (prefs.score(r.id) + 0.05f) * bias
            }
    }

    /**
     * Ask the pool. The best route starts at once; if it has not answered within [hedgeMs],
     * the next route joins the race, up to [maxParallel] at a time. First valid answer wins.
     */
    suspend fun chat(messages: JSONArray, hedgeMs: Long = 1100, maxParallel: Int = 3): Pair<String, Route> = coroutineScope {
        val queue = ArrayDeque(routes())
        if (queue.isEmpty()) {
            cooldownUntil.clear()
            queue.addAll(routes())
        }
        val results = Channel<Result<Pair<String, Route>>>(Channel.UNLIMITED)
        val jobs = mutableListOf<Job>()
        var running = 0
        val errors = mutableListOf<String>()

        fun launchNext(): Boolean {
            val r = queue.removeFirstOrNull() ?: return false
            running++
            jobs += launch(Dispatchers.IO) {
                val t0 = System.currentTimeMillis()
                val res = runCatching { call(r, messages) }
                val ms = System.currentTimeMillis() - t0
                prefs.learn(r.id, ms, res.isSuccess)
                results.send(res.map { it to r }.recoverCatching { throw Exception("${r.id}: ${it.message}") })
            }
            return true
        }

        launchNext()
        try {
            while (true) {
                val next = withTimeoutOrNull(hedgeMs) { results.receive() }
                if (next == null) {
                    if (running < maxParallel) launchNext()
                    continue
                }
                running--
                next.onSuccess { return@coroutineScope it }
                next.onFailure { errors += (it.message ?: "error") }
                if (!launchNext() && running == 0) {
                    throw AllRoutesFailed("No free AI route answered. " + errors.takeLast(3).joinToString(" | "))
                }
            }
            @Suppress("UNREACHABLE_CODE")
            throw IllegalStateException()
        } finally {
            jobs.forEach { it.cancel() }
        }
    }

    private suspend fun call(r: Route, messages: JSONArray): String {
        val body = JSONObject()
            .put("model", r.model)
            .put("messages", messages)
            .put("temperature", 0)
            .put("max_tokens", r.maxTokens)
            .put("stream", false)
        val req = Request.Builder()
            .url("${r.baseUrl}/chat/completions")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .header("User-Agent", "FreeFall/1.0 (Android)")
            .apply {
                val key = when (r.keyProvider) {
                    null -> ""
                    "custom" -> prefs.key("custom")
                    else -> prefs.key(r.keyProvider)
                }
                if (key.isNotEmpty()) header("Authorization", "Bearer $key")
            }
            .build()

        val resp = http.newCall(req).await()
        resp.use {
            val text = it.body?.string().orEmpty()
            if (it.code == 429 || it.code == 402 || it.code == 503) {
                val retry = it.header("Retry-After")?.toLongOrNull() ?: 60L
                cooldownUntil[r.id] = System.currentTimeMillis() + retry.coerceIn(10, 900) * 1000
                throw IOException("HTTP ${it.code}")
            }
            if (it.code == 401 || it.code == 403 || it.code == 404) {
                cooldownUntil[r.id] = System.currentTimeMillis() + 30 * 60_000L
                throw IOException("HTTP ${it.code}")
            }
            if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
            val content = JSONObject(text).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").optString("content", "")
            val clean = content.replace(Regex("(?s)<think>.*?</think>"), "").trim()
            if (clean.isEmpty()) throw IOException("empty reply")
            return clean
        }
    }
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) = cont.resume(response)
        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) cont.resumeWithException(e)
        }
    })
    cont.invokeOnCancellation { runCatching { cancel() } }
}
