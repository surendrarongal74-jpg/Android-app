package com.freefall.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/**
 * The see -> think -> act loop.
 * Each step: read the screen as numbered elements, ask the free AI pool for 1-3 action lines,
 * run them, wait for the UI to settle, repeat until "done".
 */
class Agent(
    private val service: AgentService,
    private val router: LlmRouter,
    private val prefs: Prefs,
) {
    sealed class Action {
        data class Tap(val n: Int) : Action()
        data class LongPress(val n: Int) : Action()
        data class Type(val n: Int?, val text: String) : Action()
        object Enter : Action()
        data class Scroll(val down: Boolean, val n: Int?) : Action()
        data class Swipe(val left: Boolean) : Action()
        object Back : Action()
        object Home : Action()
        object Recents : Action()
        object Notifications : Action()
        data class Open(val app: String) : Action()
        data class Url(val url: String) : Action()
        object Wait : Action()
        data class Ask(val question: String) : Action()
        data class Done(val message: String) : Action()

        /** Actions after which element numbers are stale, so the rest of the batch is dropped. */
        val changesScreen: Boolean
            get() = this !is Type && this !is Wait && this !is Ask
    }

    interface Ui {
        fun status(text: String)
        suspend fun confirmRisky(what: String): Boolean
        suspend fun askUser(question: String): String?
    }

    private val system = """
You are FreeFall, a fast agent that operates the user's Android phone by voice.
Each turn you get the GOAL, your RECENT ACTIONS and the current SCREEN as numbered elements.
Reply with ONLY 1 to 3 action lines, nothing else. Valid lines:
tap N
longpress N
type N "text"        (types into input N, replacing what is there)
enter                (presses search/send on the keyboard)
scroll down | scroll up | scroll down N
swipe left | swipe right
back | home | recents | notifications
open "App name"      (launch an installed app directly; fastest way to reach an app)
url "https://..."    (open a link or a web search)
wait
ask "question"       (only when the goal is truly ambiguous)
done "short result"  (goal finished, or impossible and why)
Rules:
- Use the fewest steps. Start with open "App" instead of hunting the home screen.
- Only use element numbers that are on the current SCREEN.
- To search: tap the search box or input, type, then enter.
- The goal may be in any language. Write ask/done text in the SAME language as the goal.
- Never pay, transfer money, delete data or change security settings unless the goal clearly asks for it.
- If the goal is a question you can answer from the screen, reply done "answer".
""".trimIndent()

    suspend fun run(goal: String, ui: Ui): String {
        val history = ArrayDeque<String>()
        var extra = ""
        var lastScreen = ""
        var sameCount = 0
        val maxSteps = 30

        for (step in 1..maxSteps) {
            val screen = service.reader.read()
            if (screen.text == lastScreen) sameCount++ else sameCount = 0
            lastScreen = screen.text

            val user = buildString {
                append("GOAL: ").append(goal).append('\n')
                if (extra.isNotEmpty()) append("USER ANSWERS: ").append(extra).append('\n')
                append("RECENT ACTIONS:\n")
                if (history.isEmpty()) append("(none)\n") else history.forEach { append("- ").append(it).append('\n') }
                if (sameCount >= 2) append("NOTE: the screen did not change after your last actions. Try something different.\n")
                append("SCREEN:\n").append(screen.text)
            }
            val messages = JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", user))

            ui.status("Thinking… (step $step)")
            val (reply, route) = router.chat(messages)
            val actions = parse(reply)
            if (actions.isEmpty()) {
                history.addLast("model reply was not an action: ${reply.take(60)}")
                trim(history)
                continue
            }

            for (a in actions) {
                when (a) {
                    is Action.Done -> return a.message.ifBlank { "Done" }
                    is Action.Ask -> {
                        val answer = ui.askUser(a.question)
                            ?: return "Stopped: waiting for your answer"
                        extra += " ${a.question} -> $answer;"
                        history.addLast("asked: ${a.question}")
                    }
                    else -> {
                        val el = elementFor(a, screen)
                        if (el != null && service.isRisky(el) && prefs.confirmRisky) {
                            if (!ui.confirmRisky(el.label)) return "Stopped before: ${el.label}"
                        }
                        ui.status(describe(a, screen))
                        val ok = service.perform(a, screen)
                        history.addLast("${describe(a, screen)}${if (ok) "" else " (FAILED)"} [${route.id}]")
                    }
                }
                trim(history)
                if (a.changesScreen) break
            }
            service.awaitIdle()
        }
        return "I stopped after $maxSteps steps. Try a shorter command."
    }

    private fun trim(h: ArrayDeque<String>) { while (h.size > 8) h.removeFirst() }

    private fun elementFor(a: Action, s: ScreenReader.Screen): ScreenReader.El? = when (a) {
        is Action.Tap -> s.elements.getOrNull(a.n - 1)
        is Action.LongPress -> s.elements.getOrNull(a.n - 1)
        else -> null
    }

    private fun describe(a: Action, s: ScreenReader.Screen): String = when (a) {
        is Action.Tap -> "tap ${a.n} ${s.elements.getOrNull(a.n - 1)?.label?.take(50) ?: "?"}"
        is Action.LongPress -> "long-press ${a.n}"
        is Action.Type -> "type \"${a.text.take(40)}\""
        is Action.Enter -> "enter"
        is Action.Scroll -> "scroll ${if (a.down) "down" else "up"}"
        is Action.Swipe -> "swipe ${if (a.left) "left" else "right"}"
        is Action.Back -> "back"
        is Action.Home -> "home"
        is Action.Recents -> "recents"
        is Action.Notifications -> "notifications"
        is Action.Open -> "open ${a.app}"
        is Action.Url -> "open link"
        is Action.Wait -> "wait"
        is Action.Ask -> "ask"
        is Action.Done -> "done"
    }

    companion object {
        private val Q = "[\"“”'«»「」]"
        private val quoted = Regex("$Q(.*)$Q", RegexOption.DOT_MATCHES_ALL)

        private fun arg(line: String): String =
            quoted.find(line)?.groupValues?.get(1)?.trim()
                ?: line.substringAfter(' ', "").trim()

        fun parse(reply: String): List<Action> {
            val out = mutableListOf<Action>()
            for (raw in reply.lines()) {
                val line = raw.trim().trimStart('-', '*', '`', '>', ' ').replace(Regex("^\\d+[.)]\\s*"), "").trim().trimEnd('`')
                if (line.isEmpty()) continue
                val cmd = line.substringBefore(' ').lowercase()
                val num = Regex("\\d+").find(line.substringAfter(' ', ""))?.value?.toIntOrNull()
                val a: Action? = when (cmd) {
                    "tap", "click" -> num?.let { Action.Tap(it) }
                    "longpress", "long_press", "hold" -> num?.let { Action.LongPress(it) }
                    "type", "input" -> {
                        val text = quoted.find(line)?.groupValues?.get(1)
                        val n = Regex("^\\s*(\\d+)").find(line.substringAfter(' ', ""))?.groupValues?.get(1)?.toIntOrNull()
                        text?.let { Action.Type(n, it) }
                    }
                    "enter", "submit", "search" -> Action.Enter
                    "scroll" -> Action.Scroll(!line.contains("up", true), num)
                    "swipe" -> Action.Swipe(line.contains("left", true))
                    "back" -> Action.Back
                    "home" -> Action.Home
                    "recents" -> Action.Recents
                    "notifications" -> Action.Notifications
                    "open", "launch" -> arg(line).takeIf { it.isNotEmpty() }?.let { Action.Open(it) }
                    "url" -> arg(line).takeIf { it.startsWith("http") }?.let { Action.Url(it) }
                    "wait" -> Action.Wait
                    "ask" -> Action.Ask(arg(line))
                    "done", "finish", "answer" -> Action.Done(arg(line))
                    else -> null
                }
                if (a != null) out += a
                if (out.size >= 3) break
            }
            return out
        }
    }
}

/** Thrown when the user taps Stop. */
class StoppedByUser : CancellationException("Stopped")
