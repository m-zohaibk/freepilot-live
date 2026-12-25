package com.mobilerun.portal.geminilive

import kotlin.math.abs

/**
 * Browser-grade screen engine (pure, unit-tested).
 *
 * Browser agents are accurate because the model decides on a semantic
 * element from a structured tree and code executes + verifies. This
 * object is that layer for Android's accessibility tree:
 *  - stable element identity across snapshots (index is NOT identity),
 *  - delta between snapshots (added / removed / changed / moved) so the
 *    model gets only what changed instead of a full list every tool,
 *  - semantic resolution with explicit ambiguity instead of guessing,
 *  - postcondition evaluation (done only when the screen proves it),
 *  - event-driven wait policy (check on accessibility event, bounded
 *    fallback only, never a blind fixed sleep as the success signal).
 *
 * It deliberately does not duplicate the existing safety guards
 * (search-bar, quick-share, offline-download, exact tile, link lock);
 * those stay in GeminiLiveProtocol / GeminiLiveService.
 */
object SemanticScreenEngine {

    private fun norm(s: String?): String =
        s.orEmpty().trim().lowercase().replace(Regex("\\s+"), " ")

    private fun kind(e: GeminiLiveProtocol.ElementSummary): String = when {
        e.editable -> "input"
        e.checkable -> "toggle"
        e.scrollable -> "scroll"
        e.clickable || e.webAction -> "action"
        else -> "text"
    }

    /**
     * Stable identity base. viewId is the strongest signal; without it
     * package + class + kind + label. Rect/index are never identity:
     * keyboard shifts and list inserts move both.
     */
    fun identityBase(e: GeminiLiveProtocol.ElementSummary): String {
        val pkg = norm(e.packageName)
        val vid = norm(e.viewId?.substringAfterLast('/'))
        return if (vid.isNotEmpty()) {
            "$pkg|id:$vid|${kind(e)}"
        } else {
            "$pkg|${norm(e.className.substringAfterLast('.'))}|" +
                "${kind(e)}|${norm(e.label)}"
        }
    }

    data class StableElement(val element: GeminiLiveProtocol.ElementSummary, val key: String)

    /**
     * Assign keys; exact duplicates get an ordinal by visual order
     * (top, then left, then index) so the same duplicate keeps its key
     * when unrelated elements are inserted elsewhere.
     */
    fun assignKeys(elements: List<GeminiLiveProtocol.ElementSummary>): List<StableElement> {
        val groups = elements.groupBy { identityBase(it) }
        val out = mutableListOf<StableElement>()
        for ((base, group) in groups) {
            if (group.size == 1) {
                out += StableElement(group[0], base)
            } else {
                group.sortedWith(
                    compareBy<GeminiLiveProtocol.ElementSummary> { it.rect?.top ?: Int.MAX_VALUE }
                        .thenBy { it.rect?.left ?: Int.MAX_VALUE }
                        .thenBy { it.index },
                ).forEachIndexed { i, e ->
                    out += StableElement(e, "$base#$i")
                }
            }
        }
        return out.sortedBy { it.element.index }
    }

    data class ChangedElement(
        val before: GeminiLiveProtocol.ElementSummary,
        val after: GeminiLiveProtocol.ElementSummary,
        val reasons: List<String>,
    )

    data class ScreenDelta(
        val added: List<GeminiLiveProtocol.ElementSummary>,
        val removed: List<GeminiLiveProtocol.ElementSummary>,
        val changed: List<ChangedElement>,
        val moved: List<ChangedElement>,
        val unchangedCount: Int,
    ) {
        val touchedCount: Int
            get() = added.size + removed.size + changed.size + moved.size
        val isEmpty: Boolean get() = touchedCount == 0
    }

    private fun matchScore(a: GeminiLiveProtocol.ElementSummary, b: GeminiLiveProtocol.ElementSummary): Int {
        if (norm(a.packageName).isNotEmpty() &&
            norm(b.packageName).isNotEmpty() &&
            norm(a.packageName) != norm(b.packageName)
        ) return -1
        var score = 0
        val av = norm(a.viewId?.substringAfterLast('/'))
        val bv = norm(b.viewId?.substringAfterLast('/'))
        if (av.isNotEmpty() && av == bv) score += 50
        if (norm(a.label).isNotEmpty() && norm(a.label) == norm(b.label)) {
            score += 40
        }
        if (norm(a.className) == norm(b.className)) score += 10
        if (kind(a) == kind(b)) score += 10
        val ar = a.rect
        val br = b.rect
        if (ar != null && br != null) {
            val d = abs(ar.centerX - br.centerX) + abs(ar.centerY - br.centerY)
            score += when {
                d <= 24 -> 20
                d <= 160 -> 10
                d <= 480 -> 4
                else -> 0
            }
        }
        return score
    }

    private fun changeReasons(a: GeminiLiveProtocol.ElementSummary, b: GeminiLiveProtocol.ElementSummary): List<String> {
        val r = mutableListOf<String>()
        if (norm(a.label) != norm(b.label)) r += "label"
        if (a.enabled != b.enabled) {
            r += if (b.enabled) "enabled" else "disabled"
        }
        if (a.checked != b.checked) {
            r += if (b.checked) "checked-on" else "checked-off"
        }
        if (a.selected != b.selected) {
            r += if (b.selected) "selected" else "unselected"
        }
        if (a.rangePercent != b.rangePercent) r += "value=${b.rangePercent}%"
        if (norm(a.hint) != norm(b.hint)) r += "hint"
        return r
    }

    private fun movedFar(a: GeminiLiveProtocol.ElementSummary, b: GeminiLiveProtocol.ElementSummary): Boolean {
        val ar = a.rect ?: return false
        val br = b.rect ?: return false
        return abs(ar.centerX - br.centerX) > 48 ||
            abs(ar.centerY - br.centerY) > 48
    }

    /**
     * Delta by identity matching, not by index. A state flip on the
     * same element (tile on, button enabled, slider value) is a
     * change, not a remove+add pair.
     */
    fun delta(previous: List<GeminiLiveProtocol.ElementSummary>, current: List<GeminiLiveProtocol.ElementSummary>): ScreenDelta {
        val unmatchedPrev = previous.toMutableList()
        val added = mutableListOf<GeminiLiveProtocol.ElementSummary>()
        val changed = mutableListOf<ChangedElement>()
        val moved = mutableListOf<ChangedElement>()
        var unchanged = 0
        // Best matches first so duplicates pair with their nearest twin.
        val candidates = current.flatMap { c ->
            unmatchedPrev.map { p -> Triple(matchScore(p, c), p, c) }
        }.filter { it.first >= 50 }
            .sortedByDescending { it.first }
        val matchedPrev = mutableSetOf<GeminiLiveProtocol.ElementSummary>()
        val matchedCurr = mutableSetOf<GeminiLiveProtocol.ElementSummary>()
        for ((_, p, c) in candidates) {
            if (p in matchedPrev || c in matchedCurr) continue
            matchedPrev += p
            matchedCurr += c
            val reasons = changeReasons(p, c)
            when {
                reasons.isNotEmpty() ->
                    changed += ChangedElement(p, c, reasons)
                movedFar(p, c) ->
                    moved += ChangedElement(p, c, listOf("moved"))
                else -> unchanged++
            }
        }
        added += current.filter { it !in matchedCurr }
        val removed = previous.filter { it !in matchedPrev }
        return ScreenDelta(added, removed, changed, moved, unchanged)
    }

    /**
     * Full list only when delta would mislead: first screen, app
     * change, or most of the screen turned over. Otherwise delta is
     * smaller, faster for the model, and keeps attention on the new
     * option instead of re-reading forty unchanged rows.
     */
    fun needsFullList(
        previous: List<GeminiLiveProtocol.ElementSummary>,
        current: List<GeminiLiveProtocol.ElementSummary>,
        d: ScreenDelta,
    ): Boolean {
        if (previous.isEmpty() || current.isEmpty()) return true
        val prevPkg = previous.firstNotNullOfOrNull {
            norm(it.packageName).ifEmpty { null }
        }
        val currPkg = current.firstNotNullOfOrNull {
            norm(it.packageName).ifEmpty { null }
        }
        if (prevPkg != null && currPkg != null && prevPkg != currPkg) {
            return true
        }
        val total = maxOf(previous.size, current.size)
        return d.touchedCount > 24 || d.touchedCount * 100 / total > 55
    }

    /** Compact delta text for the model. Labels are the handle. */
    fun formatDelta(d: ScreenDelta, maxItems: Int = 14): String {
        if (d.isEmpty) return "SCREEN DELTA: koi tabdeeli nahi."
        val sb = StringBuilder(
            "SCREEN DELTA (sirf tabdeeli; baqi screen waisi hai. " +
                "tap_by_label exact label use karo, purana index mat use karo):",
        )
        fun line(tag: String, e: GeminiLiveProtocol.ElementSummary, extra: String = "") {
            sb.append('\n').append(tag).append(' ')
                .append(e.index).append(": ")
                .append(e.label.ifBlank {
                    e.className.substringAfterLast('.')
                }.take(48))
            if (e.editable) sb.append(" [input]")
            if (!e.enabled) sb.append(" [disabled]")
            if (extra.isNotEmpty()) sb.append(' ').append(extra)
        }
        d.added.take(maxItems).forEach { line("+NAYA", it) }
        d.changed.take(maxItems).forEach {
            line("~BADLA", it.after, "(${it.reasons.joinToString(",")})")
        }
        d.moved.take(6).forEach { line("~HILA", it.after) }
        if (d.removed.isNotEmpty()) {
            sb.append("\n-GAYA: ").append(
                d.removed.map { it.label.trim() }
                    .filter { it.isNotEmpty() }.distinct().take(6)
                    .joinToString(", ") { "'${it.take(32)}'" },
            )
        }
        val hidden = d.touchedCount -
            minOf(d.added.size, maxItems) -
            minOf(d.changed.size, maxItems) -
            minOf(d.moved.size, 6) -
            minOf(d.removed.size, 6)
        if (hidden > 0) sb.append("\n...aur $hidden tabdeeliyan")
        return sb.toString()
    }

    sealed interface SemanticResolution {
        data class Found(val element: GeminiLiveProtocol.ElementSummary, val ambiguousCount: Int) :
            SemanticResolution
        data class Ambiguous(val candidates: List<GeminiLiveProtocol.ElementSummary>) :
            SemanticResolution
        data object NotFound : SemanticResolution
    }

    private val CONSEQUENTIAL = listOf(
        "delete", "pay", "buy", "transfer", "send", "place order",
        "uninstall", "erase", "checkout",
    )

    /**
     * Semantic resolution: exact label wins; duplicates resolve to the
     * topmost visible enabled one deterministically (first result
     * rule), except consequential actions where ambiguity must stop
     * the tap instead of guessing which Send/Delete was meant.
     */
    fun resolveSemantic(label: String, elements: List<GeminiLiveProtocol.ElementSummary>): SemanticResolution {
        val want = norm(label)
        if (want.isEmpty()) return SemanticResolution.NotFound
        val pool = elements.filter { it.enabled }
        val exact = pool.filter { norm(it.label) == want }
        if (exact.isNotEmpty()) {
            if (exact.size > 1 &&
                CONSEQUENTIAL.any { want.contains(it) }
            ) {
                return SemanticResolution.Ambiguous(exact)
            }
            val top = exact.sortedWith(
                compareBy<GeminiLiveProtocol.ElementSummary> { it.rect?.top ?: Int.MAX_VALUE }
                    .thenBy { it.rect?.left ?: Int.MAX_VALUE }
                    .thenBy { it.index },
            ).first()
            return SemanticResolution.Found(top, exact.size)
        }
        val resolved = GeminiLiveProtocol.resolveLabel(label, elements)
            ?: return SemanticResolution.NotFound
        return SemanticResolution.Found(resolved, 1)
    }

    sealed interface Postcondition {
        data object ScreenChanged : Postcondition
        data class ElementAppeared(val label: String) : Postcondition
        data class ElementGone(val label: String) : Postcondition
        data class FieldEquals(val value: String) : Postcondition
        data class ToggleState(val label: String, val on: Boolean) :
            Postcondition
    }

    /** Done only when the fresh screen proves the expected result. */
    fun postconditionMet(
        condition: Postcondition,
        before: List<GeminiLiveProtocol.ElementSummary>,
        after: List<GeminiLiveProtocol.ElementSummary>,
    ): Boolean = when (condition) {
        Postcondition.ScreenChanged ->
            !delta(before, after).isEmpty
        is Postcondition.ElementAppeared ->
            after.any { norm(it.label) == norm(condition.label) }
        is Postcondition.ElementGone ->
            after.none { norm(it.label) == norm(condition.label) }
        is Postcondition.FieldEquals ->
            after.any {
                it.editable &&
                    norm(it.label) == norm(condition.value)
            }
        is Postcondition.ToggleState ->
            after.any {
                norm(it.label).contains(norm(condition.label)) &&
                    it.checked == condition.on
            }
    }

    /**
     * Event-driven wait: when an accessibility event arrived, check
     * now; otherwise wait at most the bounded fallback (some apps
     * emit no event for canvas/WebView changes). Returns ms to wait
     * before the next check; 0 means check immediately.
     */
    fun nextWaitMs(
        eventArrived: Boolean,
        elapsedMs: Long,
        timeoutMs: Long,
        fallbackMs: Long = 90L,
    ): Long {
        if (eventArrived) return 0L
        val remaining = timeoutMs - elapsedMs
        if (remaining <= 0L) return 0L
        return minOf(fallbackMs, remaining)
    }
}
