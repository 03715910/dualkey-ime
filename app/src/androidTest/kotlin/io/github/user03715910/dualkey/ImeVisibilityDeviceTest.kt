package io.github.user03715910.dualkey

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.dualkey.core.DisplayMode
import io.github.user03715910.dualkey.data.Prefs
import io.github.user03715910.dualkey.ime.ExternalCandidateService
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File

/** Real framework focus/configuration requests from a separate test APK process. */
@RunWith(AndroidJUnit4::class)
class ImeVisibilityDeviceTest {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private val automation get()=if (InstrumentationRegistry.getArguments().getString("externalCandidateSupport")=="true")
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    else instrumentation.uiAutomation
    private val app get()=instrumentation.targetContext.applicationContext as DualKeyApp
    private val fixture="${instrumentation.context.packageName}/io.github.user03715910.dualkey.fixtures.LifecycleFixtureActivity"
    private fun shell(command: String): String=ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { String(it.readBytes()) }
    private fun main(block: ()->Unit)=instrumentation.runOnMainSync(block)
    private fun await(label: String,condition: ()->Boolean) {
        val deadline=SystemClock.uptimeMillis()+20_000
        while (SystemClock.uptimeMillis()<deadline) { if (condition()) return; SystemClock.sleep(100) }
        fail("Timed out: $label; ${diagnostic()}; fixture=${fixtureState()}; syntheticInput=${text()}")
    }
    private fun diagnostic()=shell("dumpsys activity service ${instrumentation.targetContext.packageName}/io.github.user03715910.dualkey.ime.DualKeyService")
    private fun fixtureState()=shell("dumpsys activity $fixture").lineSequence().firstOrNull { it.contains("Fixture:") }.orEmpty()
    private fun click(description: String) {
        // Invoke the fixture's own public Android actions, including while immersive UI hides nodes.
        // No broadcast/control component is shipped in the production APK.
        val result=shell("am broadcast -n ${fixture}\$FinishReceiver --es command $description")
        assertTrue(result,result.contains("Broadcast completed"))
        SystemClock.sleep(200)
        if (description=="fullscreen") {
            fun confirm(node: AccessibilityNodeInfo?): Boolean {
                if (node==null) return false
                if (node.packageName?.toString() in setOf("android","com.android.systemui") && node.text?.toString()?.equals("Got it",true)==true) {
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK); return true
                }
                for (i in 0 until node.childCount) if (confirm(node.getChild(i))) return true
                return false
            }
            // The system posts its first-use overlay after a delay, not at the fullscreen call.
            val until=SystemClock.uptimeMillis()+1200
            while (SystemClock.uptimeMillis()<until) { automation.windows.forEach { confirm(it.root) }; SystemClock.sleep(100) }
            await("immersive tutorial dismissed") {
                automation.windows.forEach { confirm(it.root) }
                fixtureState().contains("windowFocus=true")
            }
        }
    }
    private fun launch(media: String?=null, displayId: Int?=null) {
        val displayOption=displayId?.let { " --display $it" }.orEmpty()
        val result=shell("am start -W$displayOption -f 0x10008000 -n $fixture"+(media?.let { " --es media $it" } ?: ""))
        assertFalse(result,result.contains("Error"))
        await("local video playing") { fixtureState().contains("video=playing") }
    }
    private fun stableHidden() {
        await("no keyboard inset") { fixtureState().contains("ime=0;") && !ImeControl.state.value.keyboardVisible }
        // Longer than the complete manual-show retry sequence, not just a single frame.
        val until=SystemClock.uptimeMillis()+1500
        while (SystemClock.uptimeMillis()<until) {
            assertFalse("Keyboard reopened: ${diagnostic()}",ImeControl.state.value.keyboardVisible)
            assertTrue("Keyboard reserved app space: ${fixtureState()}",fixtureState().contains("ime=0;"))
            SystemClock.sleep(100)
        }
    }
    private fun rotate(landscape: Boolean) {
        click(if (landscape) "landscape" else "portrait")
        await("orientation=$landscape") { fixtureState().contains("landscape=$landscape") }
        SystemClock.sleep(400)
    }
    private fun edit() { click("edit"); await("keyboard for real editor") { ImeControl.state.value.keyboardVisible && ImeControl.state.value.editorActive } }
    private fun letters(text: String) { text.forEach { instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_A+(it-'a')) }; instrumentation.waitForIdleSync() }
    private fun text(): String? {
        val encoded=shell("dumpsys activity $fixture").lineSequence().firstOrNull { it.contains("FixtureText64:") }
            ?.substringAfter("FixtureText64:")?.trim() ?: return null
        return String(android.util.Base64.decode(encoded,android.util.Base64.NO_WRAP),Charsets.UTF_8)
    }
    private fun capture(name: String) {
        val image=automation.takeScreenshot() ?: error("No screenshot")
        File(instrumentation.targetContext.getExternalFilesDir("visibility"),"$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG,100,it) }
        image.recycle()
    }
    @Before fun setup() {
        check(android.os.Build.MODEL.contains("sdk_gphone") || android.os.Build.FINGERPRINT.contains("generic"))
        automation.serviceInfo=automation.serviceInfo.apply { flags=flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        shell("cmd statusbar collapse")
        val ime=ComponentName(instrumentation.targetContext.packageName,"io.github.user03715910.dualkey.ime.DualKeyService").flattenToShortString()
        shell("ime enable $ime"); shell("ime set $ime")
        runBlocking {
            app.settings.awaitLoaded(); app.settings.set(Prefs.hardwarePolicy,"FULL"); app.settings.set(Prefs.rememberManual,false)
            app.settings.set(Prefs.initialEnglish,false); app.settings.set(Prefs.learningEnabled,false)
            app.settings.set(Prefs.hideImeCaption,true); app.settings.clearNotificationDisplay()
        }
        main { ImeControl.requests.value=null }
        launch(); click("portrait"); await("portrait") { fixtureState().contains("landscape=false") }
    }
    @After fun cleanup() {
        shell("am broadcast -n ${fixture}\$FinishReceiver")
        main { ImeControl.requests.value=null }
    }
    @Test fun hardwareCandidatesFollowTheCursorAcrossDisplays() {
        val external=InstrumentationRegistry.getArguments().getString("candidateDisplay")?.toIntOrNull()
        Assume.assumeTrue("Provide a trusted external test display with local IME support",external!=null && external>0)
        checkNotNull(external)
        fun panelWindow()=shell("dumpsys window windows")
            .substringAfter(" DualKey hardware candidates}:", "").substringBefore("\n  Window #")
        for (displayId in listOf(0,external,0)) {
            click("close")
            launch(displayId=displayId)
            await("fixture focused on display $displayId") { fixtureState().contains("windowFocus=true") }
            click("edit")
            await("editor started on display $displayId") { ImeControl.state.value.editorActive && fixtureState().contains("focus=true") }
            main { ImeControl.request(DisplayMode.HIDDEN) }
            await("screen keyboard hidden") { ImeControl.state.value.mode==DisplayMode.HIDDEN && !ImeControl.state.value.keyboardVisible }
            shell("input -d $displayId text kyou")
            await("romaji reached the focused editor") { text()=="きょう" }
            shell("input -d $displayId keyevent ${KeyEvent.KEYCODE_SPACE}")
            await("panel anchored to the caret on display $displayId") {
                diagnostic().contains("anchor=caret, display=$displayId,") &&
                    panelWindow().contains("mDisplayId=$displayId ")
            }
            shell("input -d $displayId keyevent ${KeyEvent.KEYCODE_ENTER}")
            await("selected candidate committed on display $displayId") {
                text()=="今日" && panelWindow().isEmpty()
            }
        }
    }

    @Test fun externalCandidateWindowUsesEditorDisplayWhileImeIsOnThePhone() {
        Assume.assumeTrue(android.os.Build.VERSION.SDK_INT>=30)
        val external=InstrumentationRegistry.getArguments().getString("candidateDisplay")?.toIntOrNull()
        Assume.assumeTrue("Provide a secondary display with IME fallback to the default display",
            external!=null && external>0 && InstrumentationRegistry.getArguments().getString("externalCandidateSupport")=="true")
        checkNotNull(external)
        val component=ComponentName(instrumentation.targetContext,ExternalCandidateService::class.java)
        val enabled=shell("settings get secure enabled_accessibility_services").trim().split(':')
        val others=enabled.filter { ComponentName.unflattenFromString(it)!=component }
        Assume.assumeTrue("Enable the external candidate service on the test emulator first",others.size<enabled.size)
        if (ExternalCandidateService.active==null) {
            // Instrumentation can force-stop the target after the service was enabled.
            shell("settings put secure enabled_accessibility_services '${others.joinToString(":")}'")
            shell("settings put secure enabled_accessibility_services '${enabled.joinToString(":")}'")
        }
        await("external candidate accessibility service connected") { ExternalCandidateService.active!=null }
        click("close")
        launch(displayId=external)
        await("external fixture focused") { fixtureState().contains("windowFocus=true") }
        click("edit")
        await("editor bound to phone IME by the system") {
            val state=shell("dumpsys input_method")
            fixtureState().contains("focus=true") && ImeControl.state.value.editorActive &&
                state.contains("mCurTokenDisplayId=0") &&
                state.lineSequence().any { "mCurClient=" in it && "mSelfReportedDisplayId=$external}" in it }
        }
        main { ImeControl.request(DisplayMode.HIDDEN) }; stableHidden()
        shell("input -d $external text kyou")
        await("romaji reached the external editor") { text()=="きょう" }
        shell("input -d $external keyevent ${KeyEvent.KEYCODE_SPACE}")
        fun panelWindows()=shell("dumpsys window windows").split(Regex("(?m)^  Window #")).filter {
            it.lineSequence().firstOrNull()?.contains("DualKey hardware candidates")==true
        }
        await("candidate panel attached to external display only") {
            val windows=panelWindows()
            windows.size==1 && windows.single().contains("mDisplayId=$external ") &&
                diagnostic().contains("route=external") && text()=="今日"
        }
        fun node(description: String): AccessibilityNodeInfo? {
            fun find(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (root==null || root.contentDescription?.toString()==description) return root
                return (0 until root.childCount).firstNotNullOfOrNull { find(root.getChild(it)) }
            }
            return automation.windowsOnAllDisplays.get(external)?.firstNotNullOfOrNull { find(it.root) }
        }
        await("candidate and editor visible on the monitor") { node("物理候補：今日")!=null && node("fixture-editor")!=null }
        val panel=Rect().also(node("物理キーボードの候補一覧")!!::getBoundsInScreen)
        val field=Rect().also(node("fixture-editor")!!::getBoundsInScreen)
        assertTrue("Panel $panel should be near and above the bottom editor $field",panel.bottom<=field.top &&
            field.top-panel.bottom<=80 && Rect.intersects(Rect(field.left,0,field.right,field.top),panel))
        val row=Rect().also(node("物理候補：今日")!!::getBoundsInScreen)
        shell("input -d $external tap ${row.centerX()} ${row.centerY()}")
        await("clicking the monitor candidate commits to its editor") { text()=="今日" && panelWindows().isEmpty() }
        assertFalse(ImeControl.state.value.keyboardVisible)
    }
    private fun mediaResult()=shell("dumpsys activity $fixture").lineSequence().firstOrNull { it.contains("FixtureMedia:") }.orEmpty()
    private fun keyboardAction(label: String,action: Int=AccessibilityNodeInfo.ACTION_CLICK) {
        fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node==null) return null
            if (node.text?.toString()==label || node.contentDescription?.toString()==label) return node
            for (i in 0 until node.childCount) find(node.getChild(i))?.let { return it }
            return null
        }
        await("keyboard action $label") { automation.windows.filter { it.type==android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            .firstNotNullOfOrNull { find(it.root) }?.performAction(action)==true }
    }
    @Test fun recentScreenshotPastesWithoutAnImageOnClipboard() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT>=33)
        org.junit.Assume.assumeTrue(app.checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES)==PackageManager.PERMISSION_GRANTED)
        runBlocking {
            app.settings.set(Prefs.clipboardHistory,true)
            app.settings.set(Prefs.recentScreenshots,true)
            app.settings.state.first { it.recentScreenshots && it.clipboardHistory }
        }
        try {
            launch("images"); await("image editor window focused") { fixtureState().contains("windowFocus=true") }; edit()
            click("save-screenshot")
            assertTrue(mediaResult(),mediaResult().contains("FixtureMedia: none"))
            keyboardAction("撮ったスクショのプレビュー")
            await("screenshot received from MediaStore") { mediaResult().contains("image/png; match=true") }
            await("screenshot stored in history") { app.clipboard.screenshotState.value.isNotEmpty() }
            val saved=app.clipboard.screenshotState.value.first()
            SystemClock.sleep((saved.expiresAt-System.currentTimeMillis()).coerceAtLeast(0L)+250L)
            assertTrue(app.clipboard.screenshotState.value.contains(saved))
            click("reset-media")
            keyboardAction("貼り付け",AccessibilityNodeInfo.ACTION_LONG_CLICK)
            keyboardAction("履歴：撮ったスクショを貼り付け")
            await("expired preview screenshot received from history") { mediaResult().contains("image/png; match=true") }
            keyboardAction("貼り付け",AccessibilityNodeInfo.ACTION_LONG_CLICK)
            keyboardAction("履歴からスクショを削除")
            await("screenshot removed from history") { saved !in app.clipboard.screenshotState.value }
        } finally {
            click("delete-screenshot")
            runBlocking { app.settings.set(Prefs.recentScreenshots,false); app.settings.set(Prefs.clipboardHistory,false) }
        }
    }
    @Test fun copiedImagePreviewAndUnpastedMediaHistoryCanSendSequentially() {
        runBlocking { app.settings.set(Prefs.clipboardHistory,true); app.settings.state.first { it.clipboardHistory } }
        try {
            launch("images"); await("image editor window focused") { fixtureState().contains("windowFocus=true") }; edit()
            click("copy-test.png")
            keyboardAction("コピーしたメディアのプレビュー")
            await("PNG received from preview") { mediaResult().contains("image/png; match=true") }
            click("copy-test.jpeg")
            keyboardAction("コピープレビューを閉じる")
            keyboardAction("貼り付け。長押しで履歴",AccessibilityNodeInfo.ACTION_LONG_CLICK)
            keyboardAction("履歴を固定")
            await("JPEG pinned for permanent reuse") {
                app.clipboardMedia.pinnedEntries.value.any { it.media.mime=="image/jpeg" && it.media.file.isFile }
            }
            val pinned=app.clipboardMedia.pinnedEntries.value.single { it.media.mime=="image/jpeg" }
            keyboardAction("全削除")
            keyboardAction("通常分を削除")
            await("ordinary images cleared") { app.clipboardMedia.restoreHistory().isEmpty() }
            assertTrue("The pinned image must remain available on disk",pinned.media.file.isFile)
            keyboardAction("閉じる")
            keyboardAction("貼り付け",AccessibilityNodeInfo.ACTION_LONG_CLICK)
            keyboardAction("固定済みを表示")
            keyboardAction("画像 · JPEG")
            await("pinned JPEG received from history") { mediaResult().contains("image/jpeg; match=true") }
        } finally {
            runBlocking { app.settings.set(Prefs.clipboardHistory,false) }
            await("disabling history removes pinned media") { app.clipboardMedia.pinnedEntries.value.isEmpty() }
        }
    }
    @Test fun copiedImageRemainsInHistoryWhenCopiedWithKeyboardHidden() {
        runBlocking { app.settings.set(Prefs.clipboardHistory,true); app.settings.state.first { it.clipboardHistory } }
        try {
            launch("images"); await("image editor window focused") { fixtureState().contains("windowFocus=true") }; edit()
            main { ImeControl.request(DisplayMode.HIDDEN) }
            stableHidden()
            assertTrue(ImeControl.state.value.editorActive)
            click("copy-test.png")
            // The fixture copies from a different process, so the IME must obtain each URI from Android.
            SystemClock.sleep(700)
            click("copy-test.jpeg")
            click("expect-earlier-png")
            main { ImeControl.request(DisplayMode.FULL) }
            await("keyboard restored") { ImeControl.state.value.keyboardVisible }
            keyboardAction("貼り付け。長押しで履歴",AccessibilityNodeInfo.ACTION_LONG_CLICK)
            keyboardAction("画像 · PNG")
            await("earlier PNG received from history after a newer copy") { mediaResult().contains("image/png; match=true") }
        } finally { runBlocking { app.settings.set(Prefs.clipboardHistory,false) } }
    }
    @Test fun genericImageUriWithTextFallbackCanPreviewPasteAndEnterHistory() {
        runBlocking { app.settings.set(Prefs.clipboardHistory,true); app.settings.state.first { it.clipboardHistory } }
        try {
            launch("images"); await("image editor focused") { fixtureState().contains("windowFocus=true") }; edit()
            click("copy-generic:test.png")
            keyboardAction("コピーしたメディアのプレビュー")
            await("generic URI image pasted as PNG, not its fallback text") { mediaResult().contains("image/png; match=true") }
            assertEquals("",text())
            click("reset-media")
            keyboardAction("貼り付け",AccessibilityNodeInfo.ACTION_LONG_CLICK)
            keyboardAction("画像 · PNG")
            await("generic URI image retained in history") { mediaResult().contains("image/png; match=true") }
        } finally { runBlocking { app.settings.set(Prefs.clipboardHistory,false) } }
    }
    @Test fun imageInALaterClipboardItemCanBePastedFromHistory() {
        runBlocking { app.settings.set(Prefs.clipboardHistory,true); app.settings.state.first { it.clipboardHistory } }
        try {
            launch("images"); await("image editor focused") { fixtureState().contains("windowFocus=true") }; edit()
            click("copy-mixed:test.jpeg")
            await("JPEG retained without pasting") { app.clipboardMedia.restoreHistory().any { it.media.mime=="image/jpeg" } }
            keyboardAction("貼り付け",AccessibilityNodeInfo.ACTION_LONG_CLICK)
            keyboardAction("画像 · JPEG")
            await("later clipboard item delivered") { mediaResult().contains("image/jpeg; match=true") }
            assertEquals("",text())
        } finally { runBlocking { app.settings.set(Prefs.clipboardHistory,false) } }
    }
    @Test fun declaredImageTypeWorksWhenTheProviderOmitsItsType() {
        launch("images"); await("image editor focused") { fixtureState().contains("windowFocus=true") }; edit()
        click("copy-untyped:test.png")
        keyboardAction("貼り付け")
        await("declared PNG type delivered") { mediaResult().contains("image/png; match=true") }
        click("reset-media"); click("copy-mismatch:test.png")
        keyboardAction("貼り付け"); SystemClock.sleep(400)
        assertTrue("Do not trust a type that contradicts the provider",mediaResult().contains("FixtureMedia: none"))
        letters("ka"); await("typing still works after MIME rejection") { text()=="か" }
    }
    @Test fun unpinnedImageHistorySurvivesServiceRecreationButStillHonorsDeletion() {
        runBlocking { app.settings.set(Prefs.clipboardHistory,true); app.settings.state.first { it.clipboardHistory } }
        val ime=ComponentName(instrumentation.targetContext.packageName,"io.github.user03715910.dualkey.ime.DualKeyService").flattenToShortString()
        try {
            launch("images"); await("image editor focused") { fixtureState().contains("windowFocus=true") }; edit()
            click("copy-test.png")
            await("history persisted before restart") { app.clipboardMedia.restoreHistory().any { it.media.mime=="image/png" } }
            val restored=io.github.user03715910.dualkey.data.ClipboardMedia(instrumentation.targetContext,app.scope).restoreHistory()
            assertTrue("A new store restores staged data without the source URI",restored.any { it.media.mime=="image/png" })
            shell("ime disable $ime"); shell("ime enable $ime"); shell("ime set $ime")
            edit()
            click("copy-test.jpeg")
            click("expect-earlier-png")
            keyboardAction("貼り付け",AccessibilityNodeInfo.ACTION_LONG_CLICK)
            keyboardAction("画像 · PNG")
            await("earlier unpinned PNG is available after service recreation") { mediaResult().contains("image/png; match=true") }
            app.clipboard.clearUnpinned()
            await("deletion also clears the persistent media index") { app.clipboardMedia.restoreHistory().isEmpty() }
        } finally {
            shell("ime enable $ime"); shell("ime set $ime")
            runBlocking { app.settings.set(Prefs.clipboardHistory,false) }
        }
    }
    @Test fun richEditorReceivesImagesGifAndVideoWithActualReadGrant() {
        launch("rich"); await("rich editor window focused") { fixtureState().contains("windowFocus=true") }; edit()
        listOf("test.png" to "image/png","test.jpeg" to "image/jpeg","test.webp" to "image/webp",
            "test.gif" to "image/gif","lifecycle-video.mp4" to "video/mp4").forEach { (file,mime) ->
            click("copy-$file"); keyboardAction("貼り付け")
            await("received $mime: ${mediaResult()}") { mediaResult().contains("$mime; match=true") }
        }
        letters("ka"); await("regular text still works") { text()=="か" }
    }
    @Test fun richHistoryCanPasteAgainAndRejectUnsupportedVideo() {
        runBlocking { app.settings.set(Prefs.clipboardHistory,true); app.settings.state.first { it.clipboardHistory } }
        try {
            launch("images"); await("image editor window focused") { fixtureState().contains("windowFocus=true") }; edit()
            click("copy-test.png"); keyboardAction("貼り付け")
            await("PNG received") { mediaResult().contains("image/png; match=true") }
            click("reset-media")
            keyboardAction("貼り付け",AccessibilityNodeInfo.ACTION_LONG_CLICK)
            keyboardAction("メディア履歴：画像")
            await("history PNG received again") { mediaResult().contains("image/png; match=true") }
            click("copy-lifecycle-video.mp4"); keyboardAction("貼り付け"); SystemClock.sleep(500)
            assertTrue(mediaResult(),mediaResult().contains("FixtureMedia: none"))
            letters("ka"); await("unsupported MIME leaves text input usable") { text()=="か" }
        } finally { runBlocking { app.settings.set(Prefs.clipboardHistory,false) } }
    }
    @Test fun videoRotationAndFullscreenNeverRequestTextInput() {
        stableHidden(); assertFalse(ImeControl.state.value.editorActive)
        rotate(true); stableHidden()
        click("fullscreen"); stableHidden(); capture("landscape-video-no-keyboard")
        click("windowed"); stableHidden()
        rotate(false); stableHidden()
    }
    @Test fun pictureInPictureHomeAndAppSwitchStayHidden() {
        Assume.assumeTrue(instrumentation.targetContext.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE))
        click("pip"); await("actual PiP") { fixtureState().contains("pip=true") }; stableHidden(); capture("picture-in-picture-no-keyboard")
        shell("am start -W -a android.intent.action.MAIN -c android.intent.category.HOME")
        assertFalse(ImeControl.state.value.keyboardVisible)
        shell("am start -W -a android.settings.SETTINGS"); SystemClock.sleep(1500)
        assertFalse(ImeControl.state.value.keyboardVisible)
        launch(); stableHidden()
    }
    @Test fun activeJapaneseCompositionContinuesAcrossBothOrientations() {
        edit(); letters("k"); await("pending k") { text()=="k" }
        rotate(true); await("landscape editor shown") { ImeControl.state.value.keyboardVisible }
        letters("yo"); await("pending romaji retained") { text()=="きょ" }; capture("landscape-active-editor")
        rotate(false); letters("uha"); await("composition retained") { text()=="きょうは" }
        assertTrue(ImeControl.state.value.keyboardVisible)
        click("end-input"); stableHidden(); assertFalse(ImeControl.state.value.editorActive)
    }

    @Test fun hardwareCandidatesFitAboveTheMultilineEditorInBothOrientations() {
        runBlocking { app.settings.set(Prefs.hideImeCaption,true); app.settings.state.first { it.hideImeCaption } }
        fun find(node: AccessibilityNodeInfo?,description: String): AccessibilityNodeInfo? {
            if (node==null) return null
            if (node.contentDescription?.toString()==description) return node
            return (0 until node.childCount).firstNotNullOfOrNull { find(node.getChild(it),description) }
        }
        fun node(description: String)=automation.windows.firstNotNullOfOrNull { find(it.root,description) }
        for (landscape in listOf(false,true)) {
            rotate(landscape); click("edit")
            // The manual hidden mode intentionally persists across editor sessions.
            await("active bottom editor") { ImeControl.state.value.editorActive }
            main { ImeControl.request(DisplayMode.HIDDEN) }; stableHidden()
            letters("kyou"); instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_SPACE)
            await("visible candidate in landscape=$landscape") { node("物理候補：今日")?.isVisibleToUser==true }
            val panel=Rect().also(node("物理キーボードの候補一覧")!!::getBoundsInScreen)
            val field=Rect().also(node("fixture-editor")!!::getBoundsInScreen)
            val display=automation.takeScreenshot()
            try {
                assertTrue("Panel is inside the display: $panel",Rect(0,0,display.width,display.height).contains(panel))
                assertTrue("Panel $panel is above the bottom editor $field",panel.bottom<=field.top)
            } finally { display.recycle() }
            assertFalse(ImeControl.state.value.keyboardVisible)
            assertTrue(fixtureState(),fixtureState().contains("ime=0;"))
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
            await("panel dismissed") { node("物理キーボードの候補一覧")==null && text()?.endsWith("今日")==true }
            click("end-input"); stableHidden()
            await("editor closed") { !ImeControl.state.value.editorActive }
        }
    }
    @Test fun systemDismissalIsRespectedOnRotationAndExplicitShowStillWorks() {
        edit(); letters("kyou"); instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        stableHidden(); rotate(true); stableHidden()
        edit(); letters("ha"); await("explicit show retains composition") { text()=="きょうは" }
        assertTrue(ImeControl.state.value.keyboardVisible)
    }
    @Test fun manualHideAndShowWorkWithRealEditorAfterRotation() {
        edit(); letters("ka"); main { ImeControl.request(DisplayMode.HIDDEN) }; stableHidden()
        rotate(true); stableHidden()
        main { ImeControl.request(DisplayMode.FULL) }
        await("manual show") { ImeControl.state.value.keyboardVisible }
        assertEquals("か",text())
    }
    @Test fun delayedManualShowCannotReopenANonEditor() {
        edit(); main { ImeControl.request(DisplayMode.HIDDEN) }; SystemClock.sleep(80)
        main { ImeControl.request(DisplayMode.FULL) }; click("end-input")
        stableHidden(); rotate(true); stableHidden()
        assertFalse(ImeControl.state.value.editorActive)
    }
    @Test fun deferredManualShowWaitsForAnActualTextEditor() {
        main { ImeControl.request(DisplayMode.FULL) }
        rotate(true); click("fullscreen"); stableHidden()
        edit(); letters("ka"); await("deferred show types") { text()=="か" }
    }
    @Test fun rapidManualToggleSurvivesTheEarlierHideAcknowledgement() {
        edit(); letters("ka")
        main { ImeControl.request(DisplayMode.HIDDEN) }
        await("hide command consumed") { ImeControl.requests.value==null }
        main { ImeControl.request(DisplayMode.FULL) }
        await("rapid show") { ImeControl.state.value.keyboardVisible }
        SystemClock.sleep(1800)
        assertTrue(diagnostic(),ImeControl.state.value.keyboardVisible)
        assertEquals("か",text())
    }
}
