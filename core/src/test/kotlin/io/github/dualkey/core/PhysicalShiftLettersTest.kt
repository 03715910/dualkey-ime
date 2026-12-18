package io.github.dualkey.core

import org.junit.Assert.*
import org.junit.Test

class PhysicalShiftLettersTest {
    @Test fun resolvesAsciiBySideNotCapsOrInputCase() {
        val k=PhysicalShiftLetters()
        for (c in 'a'..'z') {
            assertEquals(c.uppercaseChar(),k.literal(1,c.code,true,true,false))
            assertEquals(c,k.literal(1,c.uppercaseChar().code,true,false,true))
            assertEquals(c.uppercaseChar(),k.literal(1,c.code,true,true,true))
            assertNull(k.literal(1,c.code,false,false,false))
        }
        for (c in "1!_あé") assertNull(k.literal(1,c.code,true,true,false))
    }
    @Test fun genericShiftTracksOnlyTheCurrentDeviceAndNeverSticks() {
        val k=PhysicalShiftLetters()
        fun letter(device: Int=1) = k.literal(device,'A'.code,true,false,false)
        k.setDown(1,false,true); assertEquals('a',letter()); assertEquals('A',letter(2))
        k.setDown(1,true,true); assertEquals('A',letter()); k.setDown(1,true,false); assertEquals('a',letter())
        k.setDown(1,false,false); assertEquals('A',letter())
        k.setDown(1,false,true); assertNull(k.literal(1,'a'.code,false,false,false)); assertEquals('A',letter())
        k.setDown(1,false,true); k.reset(); assertEquals('A',letter())
    }
}