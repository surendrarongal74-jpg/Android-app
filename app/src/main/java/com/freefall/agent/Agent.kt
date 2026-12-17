package com.freefall.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/**
 * FreeFall's brain: understand -> (open app) -> see -> think -> act -> check, until done.
 *
 * What changed from v1 (which looped and "did what it liked"):
 * 1. UNDERSTAND FIRST. The spoken command (any language) is turned into a clear task, the app to use,
 *    short steps and a "finished when" test before anything is tapped. If it's ambiguous, FreeFall asks.
 * 2. ONE MODEL PER TASK. The model that understood the task keeps driving it; v1 switched models every step.
 * 3. LOOP GUARDS. Repeating the same action on the same screen is refused, a screen seen too many times
 *    triggers a different approach, three steps with no change trigger "back", and if it's still stuck
 *    it stops and tells you where, instead of running the same command 30 times.
 * 4. CHECKED ACTIONS. Element numbers that aren't on screen are rejected before anything is tapped, apps
 *    that aren't installed come back with the closest real names, and "done" before doing anything is refused.
 * 5. NEVER ITSELF. If FreeFall's own screen is in front, it goes Home first, so it can't tap its own buttons.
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

    data class Plan(
        val task: String,
        val app: String,
        val steps: List<String>,
        val finishWhen: String,
        val language: String,
        val question: String,
        val answer: String,
    )

    interface Ui {
        fun status(title: String, text: String)
        suspend fun confirmRisky(what: String): Boolean
        suspend fun askUser(question: String): String?
    }

    /** One line per step, shown in the app's "Recent" list so you can see exactly what happened. */
    val log = mutableListOf<String>()
    var understood: String = ""
        private set

    private var route: LlmRouter.Route? = null

    // ------------------------------------------------------------------ prompts

    private val planSystem = """
You turn a spoken phone command into a precise task for an Android phone agent.
The command may be in any language or mixed (Telugu, Hindi, Tamil, English, Hinglish...) and may contain speech-recognition mistakes; fix obvious ones.
The command was heard by speech recognition: if words look wrong, use the alternatives, the installed app names and common sense to find what the user most likely said (e.g. "insta gram" = Instagram, "you tube" = YouTube, "what's up" = WhatsApp when sending a message).
If the command names no app (e.g. "search cats", "scroll down", "like this post", "go back"), it is about the APP ON SCREEN NOW; it may also continue the previous command.
Do NOT add anything the user did not ask for. Do NOT pick a different app than the one named. Keep names, numbers and message text exactly as said.
Reply with ONLY one JSON object, no markdown:
{"task":"one clear English sentence of exactly what to do","app":"the app to use, or empty if none/unclear","steps":["short step", "..."],"finish_when":"what the screen shows when the task is complete","language":"ISO code of the user's language, e.g. te, hi, en","question":"ONLY if the command cannot be done without more info (e.g. which contact), ask it in the user's language; else empty","answer":"ONLY if this is a general question that needs no phone action, the answer in the user's language; else empty"}
""".trimIndent()

    private val actSystem = """
You are FreeFall, an agent that operates the user's Android phone to complete ONE task. Be precise and literal.
Each turn you get: the TASK, the PLAN, what you have DONE so far (with results), WARNINGS, and the current SCREEN as numbered elements.
Reply in exactly this format, nothing else:
think: <one short sentence: what this screen is and what the next step of the plan is>
<1 to 3 action lines>
Valid action lines:
tap N
longpress N
type N "text"        (types into input N, replacing what is there)
enter                (presses search/send/go on the keyboard)
scroll down | scroll up | scroll down N
swipe left | swipe right
back | home | recents | notifications
open "App name"      (launch an installed app directly)
url "https://..."    (open a link)
wait                 (only while something is loading)
ask "question"       (only when you truly cannot continue without the user)
done "short result"  (task complete, or impossible and why)
Rules:
- Follow the PLAN in order. Do only what the TASK asks: never open other apps, never browse around, never tap ads or suggestions you were not asked for.
- Only use element numbers listed on the current SCREEN. Numbers change every turn.
- Check DONE before acting. Never repeat an action that already failed or did not change the screen; try a different element, scroll, or back.
- If a WARNING says you are looping, change approach completely.
- To search: type into the input, then enter. Don't tap the search icon again if the input is already there.
- When the screen matches FINISHED WHEN, reply done immediately. Do not keep going.
- Write ask/done text in the user's language (LANGUAGE).
- Never pay, transfer money, delete data or change security settings unless the TASK clearly asks for it.
""".trimIndent()

    // ------------------------------------------------------------------ run

    suspend fun run(goal: String, ui: Ui, alternatives: List<String> = emptyList(), context: String = ""): String {
        log.clear()
        val started = System.currentTimeMillis()

        // 0) "open Instagram" needs no AI at all: open it and be ready for the next command at once.
        AppIndex.explicitOpenOnly(service, goal)?.let { app ->
            understood = "Open ${app.label}"
            val cur = service.reader.read()
            val ok = cur.pkg == app.pkg || AppIndex.launch(service, app)
            log += if (ok) "open ${app.label}" else "open ${app.label} (failed)"
            return if (ok) "Opened ${app.label}" else "Couldn't open ${app.label}"
        }

        // 1) Understand, knowing which app is on screen and what you asked just before.
        ui.status("“${goal.take(80)}”", "Understanding…")
        val current = service.reader.read().let { if (it.isOwnApp) "" else it.app }
        var plan = understand(goal, "", alternatives, current, context)
        if (plan.question.isNotBlank()) {
            val answer = ui.askUser(plan.question) ?: return plan.question
            plan = understand(goal, "${plan.question} -> $answer", alternatives, current, context)
        }
        understood = plan.task
        log += "Understood: ${plan.task}" + if (plan.app.isNotBlank()) " (app: ${plan.app})" else ""
        if (plan.answer.isNotBlank() && plan.app.isBlank()) return plan.answer

        // 2) Never act on FreeFall's own screen; then open the planned app directly.
        var screen = service.reader.read()
        if (screen.isOwnApp) {
            service.perform(Action.Home, screen)
            service.awaitIdle()
        }
        if (plan.app.isNotBlank()) {
            screen = service.reader.read()
            val target = AppIndex.find(service, plan.app)
            if (target != null && screen.pkg != target.pkg) {
                ui.status(plan.task, "Opening ${target.label}…")
                if (AppIndex.launch(service, target)) {
                    log += "open ${target.label}"
                    delay(450)
                    service.awaitIdle(1800)
                }
            }
        }

        // 3) See -> think -> act, with loop guards.
        val done = ArrayDeque<String>()
        val tried = HashMap<String, Int>()      // "screenSig|action" -> times
        val visits = HashMap<Int, Int>()        // screenSig -> times seen
        var noChange = 0
        var recoveries = 0
        var badReplies = 0
        var rejectedInARow = 0
        var acted = false
        var doneRefused = false
        var feedback = ""
        var lastThink = ""
        val maxSteps = 22

        for (step in 1..maxSteps) {
            if (System.currentTimeMillis() - started > 180_000) {
                return stuck(plan, "took longer than 3 minutes")
            }
            screen = service.reader.read()
            if (screen.isOwnApp) {
                service.perform(Action.Home, screen); service.awaitIdle(); screen = service.reader.read()
            }
            val seen = (visits[screen.signature] ?: 0) + 1
            visits[screen.signature] = seen

            val warnings = buildList {
                if (feedback.isNotEmpty()) add(feedback)
                if (noChange >= 1) add("The screen did NOT change after your last action. Do something different.")
                if (seen >= 3) add("LOOP: you have been on this exact screen $seen times. Change approach (another element, scroll, back, or done if finished).")
            }
            feedback = ""

            val user = buildString {
                append("TASK: ").append(plan.task).append('\n')
                append("ORIGINAL COMMAND: ").append(goal).append('\n')
                if (plan.app.isNotBlank()) append("APP: ").append(plan.app).append('\n')
                if (plan.steps.isNotEmpty()) {
                    append("PLAN:\n"); plan.steps.forEachIndexed { i, s -> append(i + 1).append(". ").append(s).append('\n') }
                }
                if (plan.finishWhen.isNotBlank()) append("FINISHED WHEN: ").append(plan.finishWhen).append('\n')
                append("LANGUAGE: ").append(plan.language.ifBlank { "same as the command" }).append('\n')
                append("STEP: ").append(step).append(" of ").append(maxSteps).append('\n')
                append("DONE SO FAR:\n")
                if (done.isEmpty()) append("(nothing yet)\n") else done.forEach { append("- ").append(it).append('\n') }
                if (lastThink.isNotEmpty()) append("YOUR LAST THOUGHT: ").append(lastThink).append('\n')
                if (warnings.isNotEmpty()) { append("WARNINGS:\n"); warnings.forEach { append("! ").append(it).append('\n') } }
                append("SCREEN:\n").append(screen.text)
            }
            val messages = JSONArray()
                .put(JSONObject().put("role", "system").put("content", actSystem))
                .put(JSONObject().put("role", "user").put("content", user))

            ui.status(plan.task, "Thinking… step $step")
            val (reply, r) = router.chat(messages, prefer = route)
            route = r
            lastThink = Regex("(?im)^\\s*think\\s*:\\s*(.+)$").find(reply)?.groupValues?.get(1)?.trim()?.take(160).orEmpty()
            val actions = parse(reply)

            if (actions.isEmpty()) {
                badReplies++
                if (badReplies >= 3) return stuck(plan, "the AI kept giving answers I couldn't use")
                feedback = "Your last reply had no valid action line. Reply with think: ... and then action lines exactly as specified."
                continue
            }
            badReplies = 0

            val sigBefore = screen.signature
            var executedScreenChange = false
            var rejectedThisTurn = 0

            for (a in actions) {
                when (a) {
                    is Action.Done -> {
                        if (!acted && plan.steps.size > 1 && !doneRefused) {
                            doneRefused = true
                            feedback = "You said done but have not done any step of the PLAN yet. Check the SCREEN against FINISHED WHEN; if it is not finished, do the next step."
                            rejectedThisTurn++
                            break
                        }
                        log += "done: ${a.message}"
                        return a.message.ifBlank { "Done" }
                    }
                    is Action.Ask -> {
                        val answer = ui.askUser(a.question) ?: return a.question
                        done.addLast("asked \"${a.question}\" -> user said \"$answer\"")
                        log += "asked: ${a.question} -> $answer"
                    }
                    else -> {
                        val desc = describe(a, screen)
                        // Validate before touching anything.
                        val invalid = invalidReason(a, screen)
                        if (invalid != null) {
                            feedback = "REJECTED \"$desc\": $invalid"
                            rejectedThisTurn++
                            break
                        }
                        val key = "${screen.signature}|$desc"
                        val times = tried[key] ?: 0
                        if (times >= 2 || (times >= 1 && noChange >= 1)) {
                            feedback = "REJECTED \"$desc\": you already did exactly this on this same screen and it didn't help. Choose a different action."
                            rejectedThisTurn++
                            break
                        }
                        tried[key] = times + 1

                        val el = elementFor(a, screen)
                        if (el != null && service.isRisky(el) && prefs.confirmRisky) {
                            if (!ui.confirmRisky(el.label)) return "Stopped before: ${el.label}"
                        }
                        ui.status(plan.task, "Step $step · $desc")
                        val ok = service.perform(a, screen)
                        acted = true
                        if (!ok && a is Action.Open) {
                            val sug = AppIndex.suggestions(service, a.app)
                            feedback = "\"${a.app}\" is not installed." + if (sug.isNotEmpty()) " Installed apps with similar names: ${sug.joinToString(", ")}." else ""
                        }
                        done.addLast("$desc${if (ok) "" else " (FAILED)"}")
                        log += "$desc${if (ok) "" else " (failed)"}"
                        if (a.changesScreen) executedScreenChange = true
                    }
                }
                while (done.size > 12) done.removeFirst()
                if (a.changesScreen) break
            }

            if (rejectedThisTurn > 0) {
                rejectedInARow++
                if (rejectedInARow >= 3) return stuck(plan, "it kept trying the same thing")
                continue
            }
            rejectedInARow = 0

            service.awaitIdle()

            // Progress check: did the last screen-changing action change anything?
            if (executedScreenChange) {
                val after = service.reader.read().signature
                if (after == sigBefore) {
                    noChange++
                    done.addLast("(screen did not change)")
                } else noChange = 0
            }
            if (noChange >= 3) {
                recoveries++
                if (recoveries > 2) return stuck(plan, "nothing on screen was changing")
                log += "no progress, going back"
                done.addLast("back (automatic: 3 actions with no change)")
                service.perform(Action.Back, screen)
                service.awaitIdle()
                noChange = 0
            }
            if (visits.values.any { it >= 6 }) return stuck(plan, "it was going round in circles")
        }
        return stuck(plan, "it used all $maxSteps steps")
    }

    @Suppress("UNUSED_PARAMETER")
    private fun stuck(plan: Plan, why: String): String {
        val msg = "I stopped because $why. Last screen: ${service.reader.read().app.ifEmpty { "unknown" }}. Try saying it with the app name, e.g. “open WhatsApp and…”."
        log += "stopped: $why"
        return msg
    }

    private suspend fun understand(goal: String, clarification: String, alternatives: List<String>, currentApp: String, context: String): Plan {
        val apps = AppIndex.all(service).map { it.label }.distinct().sorted().joinToString(", ").take(2500)
        val user = buildString {
            append("COMMAND (speech-to-text, may contain mistakes): ").append(goal).append('\n')
            if (alternatives.isNotEmpty()) append("OTHER WAYS THE RECOGNIZER HEARD IT: ").append(alternatives.joinToString(" | ")).append('\n')
            if (currentApp.isNotBlank()) append("APP ON SCREEN NOW: ").append(currentApp).append('\n')
            if (context.isNotBlank()) append(context).append('\n')
            if (clarification.isNotBlank()) append("USER CLARIFIED: ").append(clarification).append('\n')
            append("INSTALLED APPS: ").append(apps)
        }
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", planSystem))
            .put(JSONObject().put("role", "user").put("content", user))
        return try {
            val (reply, r) = router.chat(messages, prefer = route, maxTokens = 700)
            route = r
            parsePlan(reply, goal)
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmRouter.AllRoutesFailed) {
            throw e
        } catch (e: Exception) {
            Plan(goal, "", emptyList(), "", "", "", "")
        }
    }

    private fun invalidReason(a: Action, s: ScreenReader.Screen): String? {
        val max = s.elements.size
        fun bad(n: Int?) = n != null && (n < 1 || n > max)
        return when (a) {
            is Action.Tap -> if (bad(a.n)) "element ${a.n} is not on this screen (1..$max)." else null
            is Action.LongPress -> if (bad(a.n)) "element ${a.n} is not on this screen (1..$max)." else null
            is Action.Type -> when {
                bad(a.n) -> "element ${a.n} is not on this screen (1..$max)."
                a.text.isBlank() -> "type needs text in quotes."
                else -> null
            }
            is Action.Scroll -> if (bad(a.n)) "element ${a.n} is not on this screen." else null
            is Action.Open -> if (a.app.isBlank()) "open needs an app name." else null
            else -> null
        }
    }

    private fun elementFor(a: Action, s: ScreenReader.Screen): ScreenReader.El? = when (a) {
        is Action.Tap -> s.el(a.n)
        is Action.LongPress -> s.el(a.n)
        else -> null
    }

    private fun describe(a: Action, s: ScreenReader.Screen): String = when (a) {
        is Action.Tap -> "tap ${a.n} ${s.el(a.n)?.label?.take(50) ?: "?"}"
        is Action.LongPress -> "long-press ${a.n} ${s.el(a.n)?.label?.take(40) ?: "?"}"
        is Action.Type -> "type \"${a.text.take(40)}\"" + (a.n?.let { " into $it" } ?: "")
        is Action.Enter -> "enter"
        is Action.Scroll -> "scroll ${if (a.down) "down" else "up"}"
        is Action.Swipe -> "swipe ${if (a.left) "left" else "right"}"
        is Action.Back -> "back"
        is Action.Home -> "home"
        is Action.Recents -> "recents"
        is Action.Notifications -> "notifications"
        is Action.Open -> "open ${a.app}"
        is Action.Url -> "open link ${a.url.take(50)}"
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

        fun parsePlan(reply: String, goal: String): Plan {
            val start = reply.indexOf('{')
            val end = reply.lastIndexOf('}')
            if (start < 0 || end <= start) return Plan(goal, "", emptyList(), "", "", "", "")
            return try {
                val o = JSONObject(reply.substring(start, end + 1))
                val steps = o.optJSONArray("steps")?.let { arr -> (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() } }.orEmpty()
                Plan(
                    task = o.optString("task").ifBlank { goal },
                    app = o.optString("app").trim(),
                    steps = steps.take(8),
                    finishWhen = o.optString("finish_when"),
                    language = o.optString("language"),
                    question = o.optString("question").trim(),
                    answer = o.optString("answer").trim(),
                )
            } catch (_: Exception) {
                Plan(goal, "", emptyList(), "", "", "", "")
            }
        }

        fun parse(reply: String): List<Action> {
            val out = mutableListOf<Action>()
            for (raw in reply.lines()) {
                val line = raw.trim().trimStart('-', '*', '`', '>', ' ').replace(Regex("^\\d+[.)]\\s*"), "").trim().trimEnd('`')
                if (line.isEmpty()) continue
                val cmd = line.substringBefore(' ').lowercase().trimEnd(':')
                if (cmd == "think" || cmd == "thought") continue
                val rest = line.substringAfter(' ', "")
                val num = Regex("\\d+").find(rest)?.value?.toIntOrNull()
                val a: Action? = when (cmd) {
                    "tap", "click" -> num?.let { Action.Tap(it) }
                    "longpress", "long_press", "hold" -> num?.let { Action.LongPress(it) }
                    "type", "input" -> {
                        val text = quoted.find(line)?.groupValues?.get(1)
                        val n = Regex("^\\s*(\\d+)").find(rest)?.groupValues?.get(1)?.toIntOrNull()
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
