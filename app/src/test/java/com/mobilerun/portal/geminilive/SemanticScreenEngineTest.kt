package com.mobilerun.portal.geminilive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
