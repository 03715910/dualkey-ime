package io.github.dualkey.core

import org.junit.Assert.*
import org.junit.Test
import io.github.dualkey.core.CandidatePlacement.Box
import io.github.dualkey.core.CandidatePlacement.Side
import io.github.dualkey.core.CandidatePlacement.Source

class CandidatePlacementTest {
    private fun at(safe: Box=Box(10,10,1000,800), caret: Box?=null, field: Box?=null,
        local: Boolean=false, rows: Int=7) =
        CandidatePlacement.place(safe,caret,field,288,80,36,rows,8,36,25,6,local)
    @Test fun aboveEvenWhenBelowWouldFitAndCompactFieldIsUncovered() {
        val p=at(caret=Box(700,332,701,351),field=Box(500,320,850,370))!!
        assertEquals(Side.ABOVE,p.side); assertEquals(Source.CARET,p.source)
        assertEquals(314,p.bounds.bottom); assertEquals(700,p.bounds.left)
    }
    @Test fun followsInsertionLineInTallFieldAndHonorsFreeformOriginAndRightEdge() {
        val safe=Box(420,80,1110,720)
        val p=at(safe,Box(1080,274,1081,306),Box(440,100,1100,700))!!
        assertEquals(Side.ABOVE,p.side); assertEquals(268,p.bounds.bottom)
        assertEquals(safe.right,p.bounds.right); assertTrue(p.bounds.top>=safe.top)
    }
    @Test fun flipsBelowWhenAboveWouldOnlyShowOneRowAndBelowIsGenerous() {
        val p=at(field=Box(500,70,850,100))!!
        assertEquals(Side.BELOW,p.side); assertEquals(106,p.bounds.top); assertEquals(Source.EDITOR,p.source)
    }
    @Test fun shrinksAtNavigationBarAndDropsChromeIfOnlyOneRowCanFit() {
        val safe=Box(10,10,400,114)
        val p=at(safe,field=Box(30,10,150,60))!!
        assertFalse(p.showTabs); assertFalse(p.showTitle)
        assertEquals(Box(30,66,318,114),p.bounds)
        assertNull(at(Box(10,10,75,114),field=Box(20,10,40,50)))
    }
    @Test fun neverGuessRemoteCoordinatesOrRenderOverAnUntargetableField() {
        assertNull(at()); assertNull(at(field=Box(1200,30,1300,100)))
        assertNull(at(field=Box(0,0,5000,1000)))
        assertEquals(Source.FALLBACK,at(local=true)!!.source)
    }
    @Test fun staleCaretOutsideFieldFallsBackToCurrentField() {
        val p=at(caret=Box(900,10,901,40),field=Box(50,700,850,735))!!
        assertEquals(Source.EDITOR,p.source); assertEquals(50,p.bounds.left); assertEquals(694,p.bounds.bottom)
    }
}
