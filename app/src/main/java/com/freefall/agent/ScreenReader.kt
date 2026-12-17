package com.freefall.agent

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Turns the live accessibility tree into a compact numbered list a fast text model can act on.
 *
 * Fixes over v1:
 * - FreeFall's own windows are never read, so the agent can't tap its own buttons and start itself again.
 * - The app window comes first and the status/nav bars are skipped, so element numbers point at the app.
 * - A clickable container with no words of its own is labelled with its children's text, and those
 *   children are not listed twice. The model sees `Button "Send"` instead of an empty View plus loose text.
 * - Every screen gets a signature, which the agent uses to notice when nothing changed (loop detection).
 */
class ScreenReader(private val service: AgentService) {

    data class El(val index: Int, val node: AccessibilityNodeInfo, val label: String, val bounds: Rect)

    data class Screen(
        val app: String,
        val pkg: String,
        val elements: List<El>,
        val text: String,
        val signature: Int,
    ) {
        val isOwnApp: Boolean get() = pkg.isNotEmpty() && pkg == BuildConfigPkg.NAME
        fun el(n: Int): El? = elements.getOrNull(n - 1)
    }

    fun read(maxElements: Int = 120): Screen {
        val els = mutableListOf<El>()
        val lines = StringBuilder()
        val sig = StringBuilder()
        val screenRect = service.screenRect()
        val own = service.packageName
        val roots = mutableListOf<AccessibilityNodeInfo>()
        var topPkg = ""

        try {
            val wins = service.windows.orEmpty().sortedByDescending { it.layer }
            // The package the user is looking at: the top application window that isn't ours.
            topPkg = wins.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.root?.packageName?.toString() != own }
                ?.root?.packageName?.toString().orEmpty()
            if (topPkg.isEmpty()) {
                topPkg = wins.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.root?.packageName?.toString().orEmpty()
            }
            for (w in wins) {
                val root = w.root ?: continue
                val pkg = root.packageName?.toString().orEmpty()
                if (pkg == own) continue
                val b = Rect().also { w.getBoundsInScreen(it) }
                val keep = when (w.type) {
                    AccessibilityWindowInfo.TYPE_APPLICATION -> true
                    AccessibilityWindowInfo.TYPE_INPUT_METHOD -> false // the keyboard: we type with SET_TEXT, never tap keys
                    AccessibilityWindowInfo.TYPE_SYSTEM ->
                        // Status bar and nav bar are noise; an opened notification shade or a system dialog is not.
                        b.height() > screenRect.height() * 0.35f
                    else -> false
                }
                if (keep) roots += root
            }
        } catch (_: Exception) { }
        if (roots.isEmpty()) {
            service.rootInActiveWindow?.takeIf { it.packageName?.toString() != own }?.let { roots += it }
        }

        val pkg = topPkg.ifEmpty { roots.firstOrNull()?.packageName?.toString().orEmpty() }
        val app = if (pkg.isEmpty()) "" else AppIndex.labelFor(service, pkg)

        fun wordsOf(n: AccessibilityNodeInfo): String {
            val text = n.text?.toString()?.trim().orEmpty()
            val desc = n.contentDescription?.toString()?.trim().orEmpty()
            return listOf(text, desc).filter { it.isNotEmpty() }.distinct().joinToString(" / ")
        }

        fun childText(n: AccessibilityNodeInfo, budget: Int = 3): String {
            val out = mutableListOf<String>()
            fun walk(x: AccessibilityNodeInfo?, d: Int) {
                if (x == null || d > 4 || out.size >= budget) return
                if (!x.isVisibleToUser) return
                val w = wordsOf(x)
                if (w.isNotEmpty()) out += w
                for (i in 0 until x.childCount) walk(x.getChild(i), d + 1)
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), 0)
            return out.distinct().joinToString(" · ")
        }

        fun visit(n: AccessibilityNodeInfo?, depth: Int, absorbed: Boolean) {
            if (n == null || els.size >= maxElements || depth > 45) return
            if (!n.isVisibleToUser) return
            val b = Rect().also { n.getBoundsInScreen(it) }
            if (b.width() <= 1 || b.height() <= 1 || !Rect.intersects(b, screenRect)) return

            val own = wordsOf(n)
            val hint = n.hintText?.toString()?.trim().orEmpty()
            val actionable = n.isClickable || n.isLongClickable || n.isEditable || n.isCheckable || n.isScrollable
            var childAbsorbed = absorbed

            val show = when {
                actionable -> true
                own.isNotEmpty() && !absorbed -> true
                else -> false
            }
            if (show) {
                var words = own
                if (words.isEmpty() && actionable && !n.isScrollable) {
                    words = childText(n)
                    if (words.isNotEmpty()) childAbsorbed = true
                }
                if (actionable && !n.isScrollable && words.isNotEmpty()) childAbsorbed = true
                val cls = n.className?.toString()?.substringAfterLast('.')?.let(::shortClass) ?: "View"
                val flags = buildList {
                    if (n.isEditable) add("input")
                    if (n.isScrollable) add("scrollable")
                    if (n.isCheckable) add(if (n.isChecked) "on" else "off")
                    if (n.isSelected) add("selected")
                    if (!n.isEnabled) add("disabled")
                    if (n.isFocused) add("focused")
                    if (!actionable) add("text")
                }
                // Skip empty, unlabeled actionable views that aren't inputs or lists: the model can't use them.
                val useless = words.isEmpty() && hint.isEmpty() && !n.isEditable && !n.isScrollable && !n.isCheckable
                if (!useless) {
                    val hintPart = if (hint.isNotEmpty() && hint != words) " hint=\"${hint.take(40)}\"" else ""
                    val idx = els.size + 1
                    val label = "$cls \"${words.take(70)}\"$hintPart" + if (flags.isNotEmpty()) " (${flags.joinToString(",")})" else ""
                    els += El(idx, n, label, b)
                    lines.append('[').append(idx).append("] ").append(label).append('\n')
                    sig.append(cls).append(words.take(40)).append(flags.joinToString()).append('|')
                }
            }
            for (i in 0 until n.childCount) visit(n.getChild(i), depth + 1, childAbsorbed)
        }
        roots.forEach { visit(it, 0, false) }

        val header = "App: ${app.ifEmpty { "unknown" }}${if (pkg.isNotEmpty()) " ($pkg)" else ""}\n"
        val body = if (lines.isEmpty()) "(screen has no readable elements; try wait, scroll or back)\n" else lines.toString()
        return Screen(app, pkg, els, header + body, (pkg + "#" + sig).hashCode())
    }

    private fun shortClass(c: String): String = when {
        c.contains("EditText") || c.contains("TextField") -> "Input"
        c.contains("Button") -> "Button"
        c.contains("CheckBox") || c.contains("Switch") || c.contains("Toggle") -> "Toggle"
        c.contains("Image") -> "Image"
        c.contains("TextView") -> "Text"
        c.contains("RecyclerView") || c.contains("ListView") || c.contains("ScrollView") -> "List"
        c.contains("Tab") -> "Tab"
        c.contains("WebView") -> "Web"
        else -> c.take(14)
    }
}

/** FreeFall's own package name, used to make sure the agent never operates its own screens. */
object BuildConfigPkg { const val NAME = "com.freefall.agent" }
