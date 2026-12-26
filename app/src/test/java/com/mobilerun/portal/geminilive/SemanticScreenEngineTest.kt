package com.mobilerun.portal.geminilive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SemanticScreenEngineTest {

    private fun el(
        index: Int,
        label: String,
        viewId: String? = null,
        top: Int = index * 100,
        clickable: Boolean = true,
        editable: Boolean = false,
        checkable: Boolean = false,
        checked: Boolean = false,
        enabled: Boolean = true,
        pkg: String = "com.example.app",
    ) = GeminiLiveProtocol.ElementSummary(
        index = index,
        label = label,
        className = if (editable) {
            "android.widget.EditText"
        } else {
            "android.widget.Button"
        },
        editable = editable,
        scrollable = false,
        viewId = viewId,
        rect = GeminiLiveProtocol.IntRect(0, top, 400, top + 80),
        clickable = clickable,
        checkable = checkable,
        checked = checked,
        enabled = enabled,
        packageName = pkg,
    )

    @Test
    fun stableKeySurvivesIndexAndPositionShift() {
        val before = SemanticScreenEngine.assignKeys(
            listOf(el(3, "Copy", viewId = "com.example:id/copy")),
        )[0].key
        val after = SemanticScreenEngine.assignKeys(
            listOf(
                el(1, "Banner"),
                el(7, "Copy", viewId = "com.example:id/copy", top = 900),
            ),
        )[1].key
        assertEquals(before, after)
    }

    @Test
    fun duplicateKeysAreOrdinalByVisualOrder() {
        val keys = SemanticScreenEngine.assignKeys(
            listOf(el(9, "Download", top = 500), el(2, "Download", top = 100)),
        )
        assertEquals("com.example.app|button|action|download#0",
            keys.first { it.element.index == 2 }.key)
        assertTrue(keys.first { it.element.index == 9 }.key.endsWith("#1"))
    }

    @Test
    fun deltaReportsAddedRemovedAndStateFlipNotRemoveAdd() {
        val prev = listOf(
            el(1, "Mobile data", top = 100, checkable = true, checked = false),
            el(2, "Old option", top = 200),
            el(3, "Search", top = 300, editable = true, clickable = false),
        )
        val curr = listOf(
            el(5, "Mobile data", top = 100, checkable = true, checked = true),
            el(6, "Search", top = 300, editable = true, clickable = false),
            el(7, "Copy", top = 400),
        )
        val d = SemanticScreenEngine.delta(prev, curr)
        assertEquals(listOf("Copy"), d.added.map { it.label })
        assertEquals(listOf("Old option"), d.removed.map { it.label })
        assertEquals(1, d.changed.size)
        assertEquals(listOf("checked-on"), d.changed[0].reasons)
        assertEquals(1, d.unchangedCount)
        val text = SemanticScreenEngine.formatDelta(d)
        assertTrue(text.contains("+NAYA"))
        assertTrue(text.contains("checked-on"))
        assertTrue(text.contains("-GAYA"))
    }

    @Test
    fun deltaEmptyWhenOnlyIndexChanges() {
        val prev = listOf(el(1, "Copy"), el(2, "Share"))
        val curr = listOf(el(8, "Copy", top = 100), el(9, "Share", top = 200))
        assertTrue(SemanticScreenEngine.delta(prev, curr).isEmpty)
    }

    @Test
    fun fullListOnlyOnAppChangeOrTurnover() {
        val prev = (1..10).map { el(it, "Item $it") }
        val small = prev.drop(1) + el(11, "New")
        assertFalse(
            SemanticScreenEngine.needsFullList(
                prev, small, SemanticScreenEngine.delta(prev, small),
            ),
        )
        val otherApp = prev.map { it.copy(packageName = "com.other.app") }
        assertTrue(
            SemanticScreenEngine.needsFullList(
                prev, otherApp,
                SemanticScreenEngine.delta(prev, otherApp),
            ),
        )
        assertTrue(
            SemanticScreenEngine.needsFullList(
                emptyList(), prev,
                SemanticScreenEngine.delta(emptyList(), prev),
            ),
        )
    }

    @Test
    fun duplicateExactLabelResolvesTopmost() {
        val r = SemanticScreenEngine.resolveSemantic(
            "Download",
            listOf(el(9, "Download", top = 800), el(4, "Download", top = 200)),
        )
        assertTrue(r is SemanticScreenEngine.SemanticResolution.Found)
        r as SemanticScreenEngine.SemanticResolution.Found
        assertEquals(4, r.element.index)
        assertEquals(2, r.ambiguousCount)
    }

    @Test
    fun ambiguousConsequentialLabelStops() {
        val r = SemanticScreenEngine.resolveSemantic(
            "Send",
            listOf(el(1, "Send", top = 100), el(2, "Send", top = 300)),
        )
        assertTrue(r is SemanticScreenEngine.SemanticResolution.Ambiguous)
    }

    @Test
    fun postconditionsProveResult() {
        val before = listOf(el(1, "Mobile data", checkable = true))
        val after = listOf(
            el(1, "Mobile data", checkable = true, checked = true),
            el(2, "https://youtu.be/abc", editable = true, clickable = false),
        )
        assertTrue(
            SemanticScreenEngine.postconditionMet(
                SemanticScreenEngine.Postcondition.ToggleState(
                    "Mobile data", on = true,
                ),
                before, after,
            ),
        )
        assertTrue(
            SemanticScreenEngine.postconditionMet(
                SemanticScreenEngine.Postcondition.FieldEquals(
                    "https://youtu.be/abc",
                ),
                before, after,
            ),
        )
        assertFalse(
            SemanticScreenEngine.postconditionMet(
                SemanticScreenEngine.Postcondition.ElementGone("Mobile data"),
                before, after,
            ),
        )
    }

    @Test
    fun waitPolicyIsEventFirstBoundedFallback() {
        assertEquals(
            0L,
            SemanticScreenEngine.nextWaitMs(
                eventArrived = true, elapsedMs = 10, timeoutMs = 300,
            ),
        )
        assertEquals(
            90L,
            SemanticScreenEngine.nextWaitMs(
                eventArrived = false, elapsedMs = 0, timeoutMs = 300,
            ),
        )
        assertEquals(
            20L,
            SemanticScreenEngine.nextWaitMs(
                eventArrived = false, elapsedMs = 280, timeoutMs = 300,
            ),
        )
    }

    @Test
    fun nearbyLabelResolvesUnlabeledFormInputsAboveAndLeft() {
        fun node(
            index: Int, label: String, cls: String, editable: Boolean = false,
            left: Int, top: Int, right: Int, bottom: Int,
        ) = GeminiLiveProtocol.ElementSummary(
            index = index, label = label, className = cls,
            editable = editable, scrollable = false, viewId = null,
            rect = GeminiLiveProtocol.IntRect(left, top, right, bottom),
            clickable = false,
        )
        val els = listOf(
            node(1, "Full Name *", "android.widget.TextView", false, 40, 200, 400, 240),
            node(2, "EditText", "android.widget.EditText", true, 40, 250, 1040, 350),
            node(3, "City", "android.widget.TextView", false, 40, 420, 200, 490),
            node(4, "", "android.widget.EditText", true, 240, 410, 1040, 500),
        )
        assertEquals("Full Name *", SemanticScreenEngine.nearbyLabelFor(els[1], els))
        assertEquals("City", SemanticScreenEngine.nearbyLabelFor(els[3], els))
        assertTrue(SemanticScreenEngine.isRequiredFieldLabel("Full Name *"))
        assertFalse(SemanticScreenEngine.isRequiredFieldLabel("City"))
    }

    @Test
    fun parseAndMatchFormFieldsAvoidsUrlBarAndDetectsSensitiveFields() {
        val json = SemanticScreenEngine.parseFormFieldsSpec(
            """{"Full Name":"Ali Khan","Email":"ali@gmail.com","Password":"secret"}""",
        )
        assertEquals(setOf("Full Name", "Email", "Password"), json.keys)
        assertEquals("Ali Khan", json["Full Name"])

        val lines = SemanticScreenEngine.parseFormFieldsSpec("Title: Grocery\nNote: Milk and eggs")
        assertEquals("Grocery", lines["Title"])
        assertEquals("Milk and eggs", lines["Note"])

        val fields = listOf(
            SemanticScreenEngine.FormFieldCandidate(
                index = 1, label = "https://example.org", hint = "Search or type URL",
                viewId = "com.brave.browser:id/url_bar", isUrlBar = true,
            ),
            SemanticScreenEngine.FormFieldCandidate(
                index = 2, label = "EditText", inferredLabel = "Full Name *",
                rect = GeminiLiveProtocol.IntRect(40, 250, 1040, 350), required = true,
            ),
            SemanticScreenEngine.FormFieldCandidate(
                index = 3, label = "EditText", inferredLabel = "Email address *",
                rect = GeminiLiveProtocol.IntRect(40, 420, 1040, 520), required = true,
            ),
            SemanticScreenEngine.FormFieldCandidate(
                index = 4, label = "Password", hint = "Enter password",
                rect = GeminiLiveProtocol.IntRect(40, 590, 1040, 690), isPassword = true,
            ),
        )
        assertEquals(2, SemanticScreenEngine.matchFormField("Your name", fields)?.index)
        assertEquals(3, SemanticScreenEngine.matchFormField("Email", fields, setOf(2))?.index)
        assertNull(SemanticScreenEngine.matchFormField("https://youtu.be/abc", fields))
        assertTrue(SemanticScreenEngine.isSensitiveCredentialField("Password"))
        assertTrue(SemanticScreenEngine.isSensitiveCredentialField("Card Number"))
        assertTrue(SemanticScreenEngine.isSensitiveCredentialField("CVV"))
        assertFalse(SemanticScreenEngine.isSensitiveCredentialField("Full Name"))
    }
}
