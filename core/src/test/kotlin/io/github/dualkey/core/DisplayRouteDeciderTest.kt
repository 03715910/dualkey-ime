package io.github.dualkey.core

import org.junit.Assert.*
import org.junit.Test
import io.github.dualkey.core.DisplayRouteDecider.Owner
import io.github.dualkey.core.DisplayRouteDecider.Window

class DisplayRouteDeciderTest {
    private val external=Window(17,9,Owner.EDITOR,true,true)
    private val phone=Window(3,0,Owner.EDITOR,true,true)

    @Test fun otherApplicationDoesNotMaskTheEditorAndOrderDoesNotMatter() {
        val other=phone.copy(owner=Owner.OTHER,safeField=false)
        for (ws in listOf(listOf(other,external),listOf(external,other))) {
            assertEquals(external,DisplayRouteDecider.select(ws,null))
        }
    }
    @Test fun samePackageWindowsNeedActualSystemInputFocusNotTouchActive() {
        for (ws in listOf(listOf(phone,external),listOf(external,phone))) {
            assertNull(DisplayRouteDecider.select(ws,null))
            assertEquals(external,DisplayRouteDecider.select(ws,external.id))
            assertEquals(phone,DisplayRouteDecider.select(ws,phone.id))
        }
    }
    @Test fun passwordMissingEditorAndVanishedFocusNeverFallThroughToAnotherScreen() {
        val blocked=external.copy(safeField=false)
        assertNull(DisplayRouteDecider.select(listOf(blocked),null))
        assertNull(DisplayRouteDecider.select(listOf(phone,blocked),null))
        assertNull(DisplayRouteDecider.select(listOf(phone,blocked),external.id))
        assertNull(DisplayRouteDecider.select(listOf(phone),external.id))
        assertNull(DisplayRouteDecider.select(listOf(phone,external.copy(owner=Owner.UNKNOWN)),null))
        assertNull(DisplayRouteDecider.select(emptyList(),null))
    }
    @Test fun unfocusedOrDuplicateWindowsCannotProduceAGuessedOverlay() {
        val unfocused=external.copy(inputFocused=false)
        assertNull(DisplayRouteDecider.select(listOf(unfocused),null))
        assertEquals(unfocused,DisplayRouteDecider.select(listOf(unfocused),unfocused.id))
        assertNull(DisplayRouteDecider.select(listOf(phone.copy(id=external.id),external),external.id))
    }
}
