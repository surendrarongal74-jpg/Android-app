package com.freefall.agent

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** Turns the live accessibility tree into a compact numbered list a fast text model can act on. */
class ScreenReader(private val service: AgentService) {

    data class El(val index: Int, val node: AccessibilityNodeInfo, val label: String, val bounds: Rect)

    data class Screen(val app: String, val elements: List<El>, val text: String)

    fun read(maxElements: Int = 140): Screen {
        val els = mutableListOf<El>()
        val lines = StringBuilder()
        val screenRect = service.screenRect()
        val roots = mutableListOf<AccessibilityNodeInfo>()
        try {
            service.windows
                ?.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_SYSTEM || it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                ?.sortedByDescending { it.layer }
                ?.mapNotNull { it.root }
                ?.filter { it.packageName?.toString() != service.packageName }
                ?.let { roots += it }
        } catch (_: Exception) { }
        if (roots.isEmpty()) service.rootInActiveWindow?.let { roots += it }

        val pkg = roots.firstOrNull()?.packageName?.toString().orEmpty()
        val app = AppIndex.labelFor(service, pkg)

        fun visit(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || els.size >= maxElements || depth > 40) return
            if (!n.isVisibleToUser) return
            val b = Rect().also { n.getBoundsInScreen(it) }
            if (b.width() <= 1 || b.height() <= 1 || !Rect.intersects(b, screenRect)) return

            val text = n.text?.toString()?.trim().orEmpty()
            val desc = n.contentDescription?.toString()?.trim().orEmpty()
            val hint = if (android.os.Build.VERSION.SDK_INT >= 26) n.hintText?.toString()?.trim().orEmpty() else ""
            val actionable = n.isClickable || n.isLongClickable || n.isEditable || n.isCheckable || n.isScrollable
            val hasWords = text.isNotEmpty() || desc.isNotEmpty()

            if (actionable || hasWords) {
                val cls = n.className?.toString()?.substringAfterLast('.')?.let(::shortClass) ?: "View"
                val words = listOf(text, desc).filter { it.isNotEmpty() }.distinct().joinToString(" / ").take(70)
                val flags = buildList {
                    if (n.isEditable) add("input")
                    if (n.isScrollable) add("scroll")
                    if (n.isCheckable) add(if (n.isChecked) "on" else "off")
                    if (n.isSelected) add("selected")
                    if (!n.isEnabled) add("disabled")
                    if (n.isFocused) add("focused")
                    if (!actionable) add("text")
                }
                val hintPart = if (hint.isNotEmpty() && hint != text) " hint=\"${hint.take(40)}\"" else ""
                val idx = els.size + 1
                val label = "$cls \"$words\"$hintPart" + if (flags.isNotEmpty()) " (${flags.joinToString(",")})" else ""
                els += El(idx, n, label, b)
                lines.append('[').append(idx).append("] ").append(label).append('\n')
            }
            for (i in 0 until n.childCount) visit(n.getChild(i), depth + 1)
        }
        roots.forEach { visit(it, 0) }
        val header = "App: $app${if (pkg.isNotEmpty()) " ($pkg)" else ""}\n"
        return Screen(app, els, header + if (lines.isEmpty()) "(screen has no readable elements; try wait, scroll or back)" else lines.toString())
    }

    private fun shortClass(c: String): String = when {
        c.contains("EditText") -> "Input"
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
