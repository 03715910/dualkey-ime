package io.github.dualkey.core

import org.junit.Assert.*
import org.junit.Test

class SharedHistoryPolicyTest {
    @Test fun explicitText() { assertTrue(SharedHistoryPolicy.accepts("組み立ての記録",true,true,false)) }
    @Test fun basicUrl() { assertTrue(SharedHistoryPolicy.accepts("https://example.com/path",true,true,false)) }
    @Test fun optOut() { assertFalse(SharedHistoryPolicy.accepts("note",false,true,false)) }
    @Test fun keyguard() { assertFalse(SharedHistoryPolicy.accepts("note",true,false,false)) }
    @Test fun markedSensitive() { assertFalse(SharedHistoryPolicy.accepts("note",true,true,true)) }
    @Test fun privacyRulesStillApply() {
        listOf("https://example.com/?q=test","OTP 334488","a@b.example","","a".repeat(2001)).forEach {
            assertFalse(SharedHistoryPolicy.accepts(it,true,true,false))
        }
    }
}