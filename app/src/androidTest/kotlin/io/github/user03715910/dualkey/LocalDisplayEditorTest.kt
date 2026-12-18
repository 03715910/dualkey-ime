package io.github.user03715910.dualkey

import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.widget.EditText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.user03715910.dualkey.settings.MainActivity
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicitly selected by tools/test_external_candidates.py on a disposable AVD. */
@RunWith(AndroidJUnit4::class)
class LocalDisplayEditorTest {
    @Test fun ownSettingsFieldAnchorsWithoutBridge() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val did=InstrumentationRegistry.getArguments().getString("dualkeyDisplay")?.toIntOrNull() ?: -1
        assumeTrue("explicit external display needed",did>0 && Build.VERSION.SDK_INT>=30)
        fun shell(command:String):String = ParcelFileDescriptor.AutoCloseInputStream(
            ins.uiAutomation.executeShellCommand(command)).use { String(it.readBytes(),Charsets.UTF_8) }
        val avd=shell("getprop ro.boot.qemu.avd_name").trim().ifBlank { shell("getprop ro.kernel.qemu.avd_name").trim() }
        check(Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk_gphone"))
        check(shell("getprop ro.kernel.qemu").trim()=="1" || shell("getprop ro.boot.qemu").trim()=="1")
        if (avd.isNotEmpty()) check(avd in setOf("DualKeyTest","DualKeyRegression"))
        val ctx=ins.targetContext
        check(ctx.getSystemService(DisplayManager::class.java).getDisplay(did)!=null)
        val pkg=ctx.packageName
        val service="$pkg/io.github.user03715910.dualkey.ime.DualKeyService"
        val bridge="io.github.user03715910.dualkey.ime.ExternalCandidateService"
        check(shell("settings get secure enabled_accessibility_services").trim().split(':').none {
            it=="$pkg/$bridge" || it=="$pkg/.ime.ExternalCandidateService"
        })
        fun diag()=shell("dumpsys activity service $service")
        fun checkUntil(label:String, condition:()->Boolean) {
            val end=SystemClock.uptimeMillis()+18_000
            while (SystemClock.uptimeMillis()<end) { if (condition()) return; SystemClock.sleep(130) }
            fail(label) // do not dump app content
        }
        fun main(block:()->Unit)=ins.runOnMainSync(block)
        // Public app launch identity is denied for an untrusted shell-owned virtual display on some
        // emulators. The test deliberately models the user opening the settings app on the monitor;
        // the candidate panel itself still runs under the normal production IME/app identity.
        val monitor=ActivityLifecycleMonitorRegistry.getInstance()
        fun resumedThere():MainActivity? {
            var found:MainActivity?=null
            main { found=monitor.getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().singleOrNull {
                it.window.decorView.display?.displayId==did && !it.isFinishing && !it.isDestroyed
            } }
            return found
        }
        val component="$pkg/io.github.user03715910.dualkey.settings.MainActivity"
        val launch=shell("am start -W --display $did -f 0x18000000 -n $component")
        assertFalse("Platform denied shell launch of test UI on requested display",launch.contains("SecurityException") ||
            launch.contains("Permission Denial") || launch.contains("Error:"))
        var owned:MainActivity?=null
        checkUntil("real settings activity resumed on requested display") { owned=resumedThere(); owned!=null }
        val activity=checkNotNull(owned)
        try {
            // A resumed secondary task may not receive window focus until the user taps its display.
            // Verify attachment now; require genuine focus only after input -d targets our exact field.
            checkUntil("own activity attached to the requested display") {
                var attached=false
                main { val decor=activity.window.decorView; attached=decor.isAttachedToWindow && decor.display?.displayId==did }
                attached
            }
            var editor:EditText?=null
            checkUntil("own synthetic home-screen test field") {
                main { editor=activity.window.decorView.findViewWithTag("test_input") }; editor!=null
            }
            val field=editor!!
            // This field exists for typing tests; never inspect/change a pre-populated field.
            main {
                assertTrue("home test field was not fresh",field.text.isEmpty())
                field.requestRectangleOnScreen(Rect(0,0,field.width,field.height), true)
            }
            var target=Rect()
            checkUntil("own test field visible") {
                main {
                    field.requestRectangleOnScreen(Rect(0,0,field.width,field.height),true)
                    val coords=IntArray(2); field.getLocationOnScreen(coords)
                    val rect=Rect()
                    if(field.getLocalVisibleRect(rect)) {
                        rect.offset(coords[0],coords[1]); target=rect
                    }
                }
                !target.isEmpty
            }
            shell("input -d $did tap ${target.centerX()} ${target.centerY()}")
            checkUntil("actual owned editor focused on monitor") {
                var focused=false; main { focused=field.hasFocus() && activity.hasWindowFocus() }
                focused && "fieldId=${field.id}\n" in diag().replace("\r\n","\n") && "editor=true" in diag()
            }
            fun valueIs(wanted:String,committed:Boolean=false):Boolean {
                var ok=false; main { ok=field.text.toString()==wanted &&
                    (!committed || BaseInputConnection.getComposingSpanStart(field.text)<0) }; return ok
            }
            shell("input -d $did keyevent KEYCODE_KANA"); shell("input -d $did text kyou")
            checkUntil("own editor synthetic reading") { valueIs("きょう") }
            shell("input -d $did keyevent KEYCODE_SPACE")
            val regex=Regex("""\bframe=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")
            val displayRegex=Regex("""\bmDisplayId=(\d+)\b""")
            var frame:Rect?=null
            checkUntil("single owned host panel anchored above field, bridge off") {
                val detail=diag()
                val windows=shell("dumpsys window windows").split(Regex("""(?m)^\s*Window #\d+\s+"""))
                    .filter { it.lineSequence().firstOrNull()?.contains("DualKey hardware candidates")==true &&
                        !it.contains("mHasSurface=false") && !it.contains("mViewVisibility=0x8") }
                val win=windows.singleOrNull()
                if (win!=null && displayRegex.find(win)?.groupValues?.get(1)?.toInt()==did) {
                    val xy=regex.find(win)?.groupValues?.drop(1)?.map(String::toInt)
                    if (xy!=null) frame=Rect(xy[0],xy[1],xy[2],xy[3])
                } else frame=null
                valueIs("今日") && frame!=null && ("anchor=caret" in detail || "anchor=editor" in detail) &&
                    "route=editor" in detail
            }
            assertTrue("owned panel obscures actual compact field: panel=$frame, field=$target",frame!!.bottom<=target.top)
            shell("input -d $did keyevent KEYCODE_ENTER")
            checkUntil("Enter commits in actual home-screen editor") { valueIs("今日",true) && "converting=false" in diag() }
        } finally { main { activity.finishAndRemoveTask() } }
    }
}
