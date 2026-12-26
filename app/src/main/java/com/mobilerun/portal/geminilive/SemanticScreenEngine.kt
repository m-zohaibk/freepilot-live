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

    // ---- Muse-grade semantic form understanding & batch matching ----

    data class FormFieldCandidate(
        val index: Int,
        val label: String,
        val inferredLabel: String = "",
        val hint: String? = null,
        val viewId: String? = null,
        val rect: GeminiLiveProtocol.IntRect? = null,
        val enabled: Boolean = true,
        val isUrlBar: Boolean = false,
        val isPassword: Boolean = false,
        val required: Boolean = false,
        val currentText: String = "",
    ) {
        val bestLabel: String
            get() = inferredLabel.ifBlank { hint.orEmpty() }.ifBlank { label }
    }

    private val GENERIC_INPUT_LABELS = setOf(
        "", "edittext", "autocompletetextview", "multiautocompletetextview",
        "textinputedittext", "input", "field", "text", "enter text",
        "type here", "webview", "edit text", "none",
    )

    private val SENSITIVE_FIELD_RX = Regex(
        """\b(password|passcode|passphrase|pin|cvv|cvc|card\s*number|credit\s*card|debit\s*card|ssn|social\s*security|routing\s*number|iban|otp|verification\s*code|security\s*code)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val FIELD_SYNONYMS: List<Set<String>> = listOf(
        setOf("full name", "your name", "name", "applicant name", "student name", "contact name"),
        setOf("first name", "given name", "fname", "forename"),
        setOf("last name", "surname", "family name", "lname"),
        setOf("email", "e mail", "email address", "mail", "to", "recipient", "recipients"),
        setOf("phone", "phone number", "mobile", "mobile number", "tel", "telephone", "cell", "contact number"),
        setOf("address", "street", "street address", "home address", "mailing address"),
        setOf("city", "town"),
        setOf("state", "province", "region"),
        setOf("zip", "zip code", "postal", "postal code", "postcode"),
        setOf("country", "nation"),
        setOf("company", "organization", "organisation", "business", "org", "employer"),
        setOf("title", "heading", "subject", "headline", "note title", "event title"),
        setOf("note", "notes", "body", "description", "details", "content", "message", "comment", "comments", "bio", "about", "note body"),
        setOf("username", "user name", "handle", "login id"),
        setOf("website", "site", "url", "link", "portfolio", "video link"),
        setOf("date", "dob", "birth date", "birthday", "start date", "due date"),
        setOf("search", "query", "find"),
    )

    private fun cleanFieldKey(s: String?): String =
        norm(s)
            .replace('_', ' ')
            .replace('-', ' ')
            .trimEnd(':', '*', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()

    fun isGenericInputLabel(label: String?): Boolean {
        val k = cleanFieldKey(label)
        return k in GENERIC_INPUT_LABELS || k.startsWith("http://") || k.startsWith("https://")
    }

    fun isRequiredFieldLabel(label: String?): Boolean {
        val raw = label.orEmpty().trim()
        return raw.endsWith("*") || raw.contains("(*)") ||
            raw.lowercase().contains("required")
    }

    fun isSensitiveCredentialField(
        label: String?,
        hint: String? = null,
        viewId: String? = null,
        isPasswordInput: Boolean = false,
    ): Boolean {
        if (isPasswordInput) return true
        val hay = listOf(label, hint, viewId).joinToString(" ")
            .replace('_', ' ').replace('-', ' ')
        return SENSITIVE_FIELD_RX.containsMatchIn(hay)
    }

    /**
     * Resolve an unlabeled input's `<label>` from nearby visible text
     * (directly above or to the left), mirroring Playwright/Muse label
     * association on Android WebViews, Google Forms, and native forms.
     */
    fun nearbyLabelFor(
        field: GeminiLiveProtocol.ElementSummary,
        elements: List<GeminiLiveProtocol.ElementSummary>,
    ): String {
        val fr = field.rect ?: return ""
        val candidates = elements.filter { cand ->
            cand.index != field.index &&
                !cand.editable &&
                !cand.clickable &&
                !cand.scrollable &&
                cand.rect != null &&
                cand.label.trim().length in 2..56 &&
                !cand.label.trim().lowercase().startsWith("http")
        }
        val above = candidates.mapNotNull { cand ->
            val cr = cand.rect!!
            val vGap = fr.top - cr.bottom
            val horizOverlap = minOf(fr.right, cr.right) - maxOf(fr.left, cr.left)
            val leftAligned = abs(cr.left - fr.left) <= 120
            if (vGap in -16..150 && (horizOverlap > 20 || leftAligned)) {
                val score = vGap.coerceAtLeast(0) + abs(cr.left - fr.left) / 2
                cand.label.trim() to score
            } else {
                null
            }
        }.minByOrNull { it.second }?.first
        if (!above.isNullOrBlank()) return above
        return candidates.mapNotNull { cand ->
            val cr = cand.rect!!
            val hGap = fr.left - cr.right
            val vOverlap = minOf(fr.bottom, cr.bottom) - maxOf(fr.top, cr.top)
            val sameBand = vOverlap > 0 || abs(cr.centerY - fr.centerY) <= 44
            if (hGap in -12..260 && sameBand && cand.label.trim().length <= 48) {
                cand.label.trim() to (hGap.coerceAtLeast(0) + abs(cr.centerY - fr.centerY))
            } else {
                null
            }
        }.minByOrNull { it.second }?.first.orEmpty()
    }

    /**
     * Parse batch form input: accepts a JSON object string
     * (`{"Full Name":"Ali","Email":"a@b.com"}`) or line-separated
     * `Label: value` / `Label = value` entries. Preserves field order.
     */
    fun parseFormFieldsSpec(raw: String): Map<String, String> {
        val text = raw.trim()
        val out = LinkedHashMap<String, String>()
        if (text.isEmpty()) return out
        if (text.startsWith("{")) {
            val parsed = runCatching {
                val obj = org.json.JSONObject(text)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next().trim()
                    if (k.isNotEmpty()) {
                        out[k] = obj.opt(k)?.toString()?.trim().orEmpty()
                    }
                }
                true
            }.getOrDefault(false)
            if (parsed && out.isNotEmpty()) return out
        }
        for (line in text.lines()) {
            val trimmed = line.trim().removePrefix("-").removePrefix("•").trim()
            if (trimmed.isEmpty()) continue
            val colonIdx = trimmed.indexOf(':')
            val eqIdx = trimmed.indexOf('=')
            val sep = when {
                colonIdx > 0 && (eqIdx <= 0 || colonIdx < eqIdx) -> colonIdx
                eqIdx > 0 -> eqIdx
                else -> -1
            }
            if (sep <= 0) continue
            val k = trimmed.substring(0, sep).trim().trim('"', '\'')
            val v = trimmed.substring(sep + 1).trim().trim('"', '\'')
            if (k.isNotEmpty()) out[k] = v
        }
        return out
    }

    private fun synonymGroup(key: String): Int =
        FIELD_SYNONYMS.indexOfFirst { group -> group.any { it == key } }

    /**
     * Score and match a requested field key (e.g. `"Full Name"`) against
     * available form fields. Never returns a used/disabled field, and
     * never matches browser `url_bar`/`omnibox` unless explicitly asked.
     */
    fun matchFormField(
        targetKey: String,
        candidates: List<FormFieldCandidate>,
        usedIndices: Set<Int> = emptySet(),
    ): FormFieldCandidate? {
        val want = cleanFieldKey(targetKey)
        if (want.isEmpty()) return null
        val wantsUrlBar = want.contains("url bar") || want.contains("address bar") || want.contains("omnibox")
        val wantGroup = synonymGroup(want)
        val wantWords = want.split(' ').filter { it.length >= 2 }.toSet()

        fun scoreField(c: FormFieldCandidate): Int {
            if (!c.enabled || c.index in usedIndices) return -1
            if (c.isUrlBar && !wantsUrlBar) return -1
            val vidShort = c.viewId?.substringAfterLast('/')
            val keys = listOf(c.inferredLabel, c.hint, c.label, vidShort)
                .map { cleanFieldKey(it) }
                .filter { it.isNotEmpty() }
            if (keys.isEmpty()) return -1
            var best = 0
            for (k in keys) {
                val candGroup = synonymGroup(k)
                val s = when {
                    k == want -> 120
                    wantGroup >= 0 && candGroup == wantGroup -> 100
                    want.length >= 3 && k.contains(want) -> 85
                    k.length >= 3 && want.contains(k) -> 80
                    wantGroup >= 0 && FIELD_SYNONYMS[wantGroup].any { syn ->
                        syn.length >= 3 && Regex("""\b${Regex.escape(syn)}\b""").containsMatchIn(k)
                    } -> 78
                    else -> {
                        val kWords = k.split(' ').filter { it.length >= 2 }.toSet()
                        val overlap = wantWords.intersect(kWords).size
                        if (overlap > 0 && wantWords.isNotEmpty()) 45 + overlap * 15 else 0
                    }
                }
                if (s > best) best = s
            }
            return best
        }

        return candidates
            .map { it to scoreField(it) }
            .filter { it.second >= 45 }
            .maxWithOrNull(
                compareBy<Pair<FormFieldCandidate, Int>> { it.second }
                    .thenBy { if (it.first.isUrlBar) 0 else 1 }
                    .thenByDescending { -(it.first.rect?.top ?: Int.MAX_VALUE) },
            )?.first
    }
}
