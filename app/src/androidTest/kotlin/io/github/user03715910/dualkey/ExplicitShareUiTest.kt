package io.github.user03715910.dualkey

import android.content.Intent
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.user03715910.dualkey.data.Prefs
import io.github.user03715910.dualkey.settings.SaveSharedTextActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExplicitShareUiTest {
    /** Synthetic text in the test-only emulator; never run this on a user's keyboard. */
    @Test fun confirmingIsRequiredAndWritesOnlyTheChosenPlainText() = runBlocking {
        assumeTrue(Build.MODEL.contains("sdk_gphone") || Build.FINGERPRINT.contains("generic"))
        val ins=InstrumentationRegistry.getInstrumentation()
        val app=ins.targetContext.applicationContext as DualKeyApp
        app.settings.awaitLoaded()
        val originallyEnabled=app.settings.state.value.clipboardHistory
        val note="Fold shared synthetic example"
        fun launch() {
            val intent=Intent(app,SaveSharedTextActivity::class.java).setAction(Intent.ACTION_SEND)
                .setType("text/plain").putExtra(Intent.EXTRA_TEXT,note)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ins.startActivitySync(intent)
        }
        suspend fun button(label: String): AccessibilityNodeInfo=withTimeout(15_000) {
            var found: AccessibilityNodeInfo?=null
            while (found==null) {
                found=ins.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label)
                    ?.firstOrNull { it.isClickable && it.isEnabled }
                if (found==null) delay(100)
            }
            found
        }
        try {
            app.settings.set(Prefs.clipboardHistory,true)
            withTimeout(10_000) { app.settings.state.first { it.clipboardHistory } }
            assumeTrue(app.clipboard.current().none { it.text==note })
            launch()
            val cancel=button(app.getString(android.R.string.cancel))
            assertTrue(app.clipboard.current().none { it.text==note })
            assertTrue(cancel.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            ins.waitForIdleSync()
            assertTrue(app.clipboard.current().none { it.text==note })
            launch()
            assertTrue(button(app.getString(R.string.share_history_confirm)).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            withTimeout(10_000) { app.clipboard.state.first { entries -> entries.any { it.text==note } } }
            assertEquals(1,app.clipboard.current().count { it.text==note })
        } finally {
            app.clipboard.current().firstOrNull { it.text==note }?.let(app.clipboard::remove)
            app.settings.set(Prefs.clipboardHistory,originallyEnabled)
        }
    }
}