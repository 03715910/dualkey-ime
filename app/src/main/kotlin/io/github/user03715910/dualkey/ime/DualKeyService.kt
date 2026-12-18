package io.github.user03715910.dualkey.ime

import android.content.*
import android.content.res.Configuration
import android.database.ContentObserver
import android.net.Uri
import android.inputmethodservice.InputMethodService
import android.media.AudioManager
import android.hardware.display.DisplayManager
import android.graphics.Rect
import android.os.*
import android.text.InputType
import android.view.*
import android.view.inputmethod.*
import android.widget.Toast
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.ViewCompat
import io.github.dualkey.core.*
import io.github.user03715910.dualkey.*
import io.github.user03715910.dualkey.data.*
import io.github.user03715910.dualkey.settings.MainActivity
import io.github.user03715910.dualkey.translation.TranslationEngine
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.drop

class DualKeyService : InputMethodService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app get() = application as DualKeyApp
    private val settings get() = app.settings.state.value
    private val composer = Composer(preserveAsciiBangAndQuestion = true)
    private val visibility = VisibilityController()
    private val conversion get() = app.japaneseDictionary.engine.value
    private data class CandidateQuery(val reading: String, val alternateReading: String?, val prediction: Boolean, val limit: Int,
        val dictionary: Map<String, List<String>>, val engine: ConversionEngine, val learning: LearningSnapshot,
        val semantic: JapaneseLexicon?,val symbols: Map<String,List<String>>,val context: Candidate?,
        val expressions: ExpressionCandidates,val emoji: Boolean,val face: Boolean,
        val includeLeading: Boolean, val previousRight: Int, val manualHead: String?, val preserveRemainder: Boolean)
    private var conversionSession: ConversionSession? = null
    private var candidateQuery: CandidateQuery? = null
    private var candidateJob: Job? = null
    private var candidateLoading=false
    private var requestedReading=""
    private var requestedLimit=0
    private val translator = TranslationEngine()
    private var ui: KeyboardUi? = null
    private val hardwarePanel by lazy {
        HardwareCandidatePanel({ candidate ->
            if (hardwareCandidates && candidate in candidateRecords) commitCandidate(candidate)
        }, ::chooseHardwareMode, {
            if (hardwareCandidates && canLoadMoreHardwareCandidates()) moreCandidates()
        })
    }
    private var hardwareEditor: CandidateEditor?=null
    private val localEditorPreDraw=ViewTreeObserver.OnPreDrawListener {
        if (hardwareCandidates) showHardwareCandidates()
        true
    }
    private val routeDisplays by lazy { getSystemService(DisplayManager::class.java) }
    private var activeRouteDisplays=emptySet<Int>()
    private data class RouteScreen(val id:Int,val rotation:Int,val width:Int,val height:Int)
    private var routeSignature=emptySet<RouteScreen>()
    @Suppress("DEPRECATION")
    private fun refreshRouteDisplays(): Boolean {
        val signature=routeDisplays.displays.filter {
            it.isValid && it.state!=Display.STATE_OFF && it.state!=Display.STATE_DOZE && it.state!=Display.STATE_DOZE_SUSPEND
        }.map { d ->
            val size=android.graphics.Point().also(d::getRealSize)
            RouteScreen(d.displayId,d.rotation,size.x,size.y)
        }.toSet()
        if (routeSignature==signature) return false
        routeSignature=signature
        activeRouteDisplays=signature.map { it.id }.toSet()
        return true
    }
    private val routeDisplayListener=object : DisplayManager.DisplayListener {
        private fun changed() {
            if (!refreshRouteDisplays()) return
            hardwarePanel.clearCursor()
            if (hardwareCandidates) { requestCandidateCursor(); showCandidates() }
        }
        override fun onDisplayAdded(displayId:Int)=changed()
        override fun onDisplayChanged(displayId:Int)=changed()
        override fun onDisplayRemoved(displayId:Int)=changed()
    }
    private var hardwareCandidates=false
    private var hardwareComposition=false
    private val hardwarePredictionOpen get() = hardwareCandidates && !converting && !composer.isEmpty
    private var hardwareMode=CandidateMode.ALL
    private var candidateHostRequested=false
    private var candidateHostRetry: Job?=null
    private var unclippedImeHeight: Int?=null
    private var windowShown=false
    private var lastShowNotificationCheck: Long?=null
    private var displayEpoch=0L
    private var displayRetry: Job?=null
    private var notificationAttemptId=-1L
    private var notificationAttemptSession=-1L
    // A display preference is not a request to open a window. The OS owns that request.
    private var editorRequested=false
    private var ownHidePending=false
    private var ownHideSettlesAt=0L
    private var changingConfiguration=false
    private var updatingVisibility=false
    private data class EditorKey(val packageName: String?,val fieldId: Int,val type: Int,val options: Int)
    private var editorKey: EditorKey?=null
    private data class RotationComposition(val editor: EditorKey,val text: String,val end: Int,val expires: Long)
    // A second framework restart can arrive several seconds after the configuration callback.
    // Restoration still requires the same editor, cursor, and owned text.
    private val rotationRestoreWindow=6_000L
    private var rotationComposition: RotationComposition?=null
    private var composingEnd: Int?=null
    private var compositionRestoreJob: Job?=null
    private val lifecycleStates=ArrayDeque<String>()
    private fun lifecycleState(value: String) { lifecycleStates.addLast(value); while (lifecycleStates.size>8) lifecycleStates.removeFirst() }
    private var english = false
    private var shift = 0
    private var lastShift = 0L
    private var symbolPage: SymbolPage? = null
    private var sensitive = false
    private var forceAsciiInput = false
    private var asciiPunctuation = false
    private var predictionsAllowed = true
    private var japaneseConversionAllowed = false
    private var learningAllowed = false
    private var contextAllowed = false
    private data class CommittedTail(val word: Candidate,val position: Int?)
    private var committedTail: CommittedTail? = null
    private var continuationCandidates = false
    private var numeric = false
    private var candidates = emptyList<String>()
    private var candidateRecords = emptyList<Candidate>()
    private var candidateLists = CandidateLists()
    private var selected = -1
    private var converting = false
    private var englishWord = ""
    private var session = 0L
    private var revision = 0L
    private var translationJob: Job? = null
    private var variant: CompositionVariant? = null
    private var verifiedEnglishVariant: CompositionVariant? = null
    private var variantJob: Job? = null
    private val physicalShiftLetters = PhysicalShiftLetters()
    private val consumed = mutableSetOf<Int>()
    private var inputStarted = false
    private var lastPolicy: HardwarePolicy? = null
    private val clipboardManager by lazy { getSystemService(ClipboardManager::class.java) }
    private var clipboardShowing=false
    private var clipboardHistoryWasEnabled=false
    private var mediaPasteJob: Job?=null
    private var mediaCaptureJob: Job?=null
    private var capturingMedia=-1L
    private var mediaHistory=emptyList<MediaHistoryEntry>()
    private var mediaHistoryEpoch=0L
    private var clipboardPreviewJob: Job?=null
    private var screenshotJob: Job?=null
    private var screenshotObserverRegistered=false
    private var displayedScreenshot: RecentScreenshot?=null
    private var dismissedScreenshot: RecentScreenshot?=null
    private val screenshotObserver=object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { refreshScreenshot() }
    }
    private var previewTimestamp=-1L
    private var dismissedPreview=-1L
    private var observedMedia=-1L
    private var observedText=-1L
    private val pendingText=mutableSetOf<Pair<Long,String>>()
    private var selectionEpoch=0L
    private data class EditorSelection(val start: Int,val end: Int) {
        val length get() = kotlin.math.abs(start-end)
    }
    private data class Reconversion(val selection: EditorSelection,val text: String,val session: Long)
    private var editorSelection: EditorSelection?=null
    private var reconversion: Reconversion?=null
    private var reconversionJob: Job?=null
    private val selectionConversionAllowed get()=hasEditor() && japaneseConversionAllowed &&
        !forceAsciiInput && composer.isEmpty && englishWord.isEmpty()
    private fun canReconvert(physical: Boolean) = selectionConversionAllowed && editorSelection!=null &&
        (physical || !asciiPunctuation && windowShown && isInputViewShown && visibility.mode!=DisplayMode.HIDDEN)
    private var blockedClipTimestamp=-1L
    private val clipboardListener=ClipboardManager.OnPrimaryClipChangedListener {
        if (hasEditor() && !clipboardEligible()) {
            blockedClipTimestamp=runCatching { clipboardManager.primaryClipDescription?.timestamp }.getOrNull() ?: -1L
        } else if (hasEditor()) {
            captureClipboard()
            refreshClipboardPreview()
        }
    }

    // Explicit support diagnostics contain state only, never composing or committed text.
    override fun dump(fd: java.io.FileDescriptor?,writer: java.io.PrintWriter?,args: Array<out String>?) {
        writer?.println("DualKey: requested=$hardwareCandidates, converting=$converting, continuation=$continuationCandidates, selected=$selected, choices=${candidates.size}")
        writer?.println("started=$inputStarted, sensitive=$sensitive, english=$english, predictions=$predictionsAllowed, mode=${visibility.mode}")
        writer?.println("action=${(currentInputEditorInfo?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION}")
        writer?.println("fieldId=${currentInputEditorInfo?.fieldId}")
        writer?.println("editor=${hasEditor()}, windowShown=$windowShown, editorRequested=$editorRequested, candidateHost=$candidateHostRequested")
        writer?.println("lifecycle=${lifecycleStates.joinToString(" / ")}, ownHide=$ownHidePending")
        writer?.println("ownLocal=${CandidateEditor.status(currentInputEditorInfo,packageName)}, watched=${hardwareEditor!=null}")
        writer?.println("activeDisplays=${activeRouteDisplays.size}, verifiedRoute=${ExternalCandidateService.active?.routeStatus ?: "bridge-inactive"}")
        writer?.println("attributeToken=${window?.window?.attributes?.token!=null}, decorToken=${window?.window?.decorView?.windowToken!=null}, panel=${hardwarePanel.status}")
        if (Build.VERSION.SDK_INT>=30) writer?.println("captionVisible=${window?.window?.decorView?.rootWindowInsets?.isVisible(WindowInsets.Type.captionBar())}")
    }

    override fun onCreate() {
        super.onCreate()
        refreshRouteDisplays(); routeDisplays.registerDisplayListener(routeDisplayListener,Handler(Looper.getMainLooper()))
        clipboardManager.addPrimaryClipChangedListener(clipboardListener)
        scope.launch { app.symbols.entries.collect { refreshCandidates() } }
        scope.launch { app.expressions.entries.collect { refreshCandidates() } }
        scope.launch { app.clipboard.screenshotState.collect { if (clipboardShowing) clipboardHistory() } }
        scope.launch { app.clipboardMedia.pinnedEntries.collect { if (clipboardShowing) clipboardHistory() } }
        scope.launch { app.clipboard.state.collect { if (clipboardShowing) clipboardHistory() } }
        scope.launch { app.clipboard.clearEvents.drop(1).collect { clearMediaHistory(); if (clipboardShowing) clipboardHistory() } }
        scope.launch { app.japaneseDictionary.engine.collect { refreshCandidates(); scheduleReconversion() } }
        scope.launch { app.semanticDictionary.lexicon.collect { refreshCandidates() } }
        scope.launch { app.japaneseDictionary.message.collect { ui?.dictionaryStatus(it) } }
        scope.launch { app.learning.state.collect { refreshCandidates() } }
        scope.launch {
            app.settings.awaitLoaded()
            mediaHistory=app.clipboardMedia.restoreHistory()
            mediaHistory.forEach(::watchMediaExpiry)
            app.settings.state.collect {
            if (it.preferencesReadable && !it.clipboardHistory) clearMediaHistory()
            if (it.clipboardHistory && !clipboardHistoryWasEnabled) {
                previewTimestamp=-1L
                captureClipboard()
                refreshClipboardPreview()
            }
            clipboardHistoryWasEnabled=it.clipboardHistory
            if (lastPolicy!=null && lastPolicy!=it.policy) visibility.manual=null
            lastPolicy=it.policy
            visibility.policy = it.policy
            detectHardware()
            rebuild()
            refreshCandidates()
            applyVisibility(false)
            refreshScreenshot()
            if (clipboardShowing) clipboardHistory()
        } }
        scope.launch { ImeControl.requests.collect { request -> if (request!=null && hasEditor()) applyDisplayRequest(request) } }
        scope.launch { app.hardwareKeyboardConnected.collect { if (it!=visibility.connected) hardwareChanged() } }
        scope.launch { ExternalCandidateService.changes.collect { if (hardwareCandidates) showHardwareCandidates() } }
    }
    override fun onCreateInputView(): View = KeyboardUi(this,::onScreenKey,::feedback).also { ui=it; it.dictionaryStatus(app.japaneseDictionary.message.value); rebuild(); refreshCandidates(); updateNavigationAppearance() }.root
    override fun onWindowShown() {
        super.onWindowShown(); windowShown=true
        lifecycleState("shown")
        if (!hasEditor() || (visibility.mode==DisplayMode.HIDDEN && !candidateHostRequested)) { applyVisibility(false); return }
        if (!candidateHostRequested && isInputViewShown) editorRequested=true
        if (!ownHidePending && SystemClock.uptimeMillis()>=ownHideSettlesAt) displayRetry?.cancel()
        updateNavigationAppearance(); publishVisibility()
        captureClipboard()
        refreshClipboardPreview()
        refreshScreenshot()
        window?.window?.decorView?.post {
            updateCaptionVisibility()
            acknowledgeDisplayedNotification()
            scheduleReconversion()
            if (windowShown && hardwareCandidates) { requestCandidateCursor(); showHardwareCandidates() }
        }
    }
    override fun onWindowHidden() {
        val wasShown=windowShown
        val own=ownHidePending || updatingVisibility
        val expected=own || (!wasShown && SystemClock.uptimeMillis()<ownHideSettlesAt)
        if (ownHidePending && wasShown) ownHideSettlesAt=maxOf(ownHideSettlesAt,SystemClock.uptimeMillis()+350)
        ownHidePending=false
        lifecycleState("hidden(own=$expected)")
        windowShown=false; clearClipboardPreview(); cancelReconversion(); candidateHostRequested=false
        if (!expected || !hasEditor() || hardwareEditor==null) closeHardwarePanel()
        if (!expected || !hasEditor()) {
            hardwareCandidates=false
            candidateHostRetry?.cancel()
        }
        stopScreenshot()
        updateCaptionVisibility()
        if (!changingConfiguration && !expected) systemDismissed()
        if (expected && hardwareCandidates) retryCandidateHost()
        publishVisibility(); super.onWindowHidden()
    }
    private fun systemDismissed() {
        editorRequested=false; displayEpoch++; displayRetry?.cancel()
    }
    override fun onCreateCandidatesView(): View = object: View(this) {
        override fun onMeasure(widthMeasureSpec: Int,heightMeasureSpec: Int) {
            // InputMethodService supplies WRAP_CONTENT, so the host must explicitly measure to zero.
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec),0)
        }
    }
    override fun onComputeInsets(outInsets: InputMethodService.Insets) {
        super.onComputeInsets(outInsets)
        val decor=window?.window?.decorView
        if (!hasEditor() || visibility.mode==DisplayMode.HIDDEN || (candidateHostRequested && !editorRequested)) {
            // The empty candidates host keeps the IME's subwindow available without reserving keyboard space.
            val height=decor?.height ?: 0
            outInsets.contentTopInsets=height; outInsets.visibleTopInsets=height
            outInsets.touchableInsets=InputMethodService.Insets.TOUCHABLE_INSETS_REGION
            outInsets.touchableRegion.setEmpty()
        } else if (decor!=null) {
            visibleKeyboard()?.takeUnless { it.isLayoutRequested }?.let { keys ->
                val top=IntArray(2).also(keys::getLocationInWindow)[1].coerceIn(0,decor.height)
                outInsets.contentTopInsets=top; outInsets.visibleTopInsets=top
            }
        }
        // The window can be resized or its navigation insets changed without a new key event.
        if (decor!=null && hardwareCandidates) {
            decor.removeCallbacks(repositionHardwarePanel)
            decor.postOnAnimation(repositionHardwarePanel)
        }
    }
    private val repositionHardwarePanel=Runnable {
        if (windowShown && hardwareCandidates) showHardwareCandidates()
    }
    private fun visibleKeyboard()=ui?.root?.takeIf {
        visibility.mode!=DisplayMode.HIDDEN && isInputViewShown && it.isShown && it.height>0
    }
    override fun onFinishInputView(finishingInput: Boolean) {
        stopScreenshot()
        // Hiding only the UI must not finish the composing span owned by the still-active IME.
        if (finishingInput) super.onFinishInputView(true)
    }
    override fun onFinishCandidatesView(finishingInput: Boolean) {
        if (finishingInput) super.onFinishCandidatesView(true)
    }
    private fun updateNavigationAppearance() {
        window?.window?.let { w -> WindowCompat.getInsetsController(w,w.decorView).isAppearanceLightNavigationBars=
            resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES }
        updateCaptionVisibility()
    }
    private fun updateCaptionVisibility() {
        window?.window?.let { w ->
            val candidatesOnly=candidateHostRequested && (visibility.mode==DisplayMode.HIDDEN || !editorRequested)
            if (settings.hideImeCaption && (candidatesOnly || ownHidePending && unclippedImeHeight!=null)) {
                // Leave a surface to attach the panel to, with no room for the IME navigation strip.
                if (unclippedImeHeight==null) unclippedImeHeight=w.attributes.height
                if (w.attributes.height!=1) w.setLayout(w.attributes.width,1)
            } else unclippedImeHeight?.let { height ->
                unclippedImeHeight=null
                w.setLayout(w.attributes.width,height)
            }
            if (Build.VERSION.SDK_INT<30) return
            val controller=WindowCompat.getInsetsController(w,w.decorView)
            if (settings.hideImeCaption && (!hasEditor() || visibility.mode==DisplayMode.HIDDEN || (candidateHostRequested && !editorRequested))) controller.hide(WindowInsetsCompat.Type.captionBar())
            else controller.show(WindowInsetsCompat.Type.captionBar())
            ViewCompat.requestApplyInsets(w.decorView)
        }
    }
    private fun publishVisibility() {
        acknowledgeDisplayedNotification()
        val active=hasEditor()
        ImeControl.state.value=ImeControl.UiState(active,active && windowShown && isInputViewShown && visibility.mode!=DisplayMode.HIDDEN,visibility.mode)
    }
    private fun restoreShowNotificationOnEditing() {
        if (!visibility.connected || ImeControl.state.value.keyboardVisible || !hasEditor()) return
        val now=SystemClock.uptimeMillis()
        if (lastShowNotificationCheck?.let { now-it<1000L }==true) return
        lastShowNotificationCheck=now
        KeyboardVisibilityNotification.restoreShowActionIfMissing(this)
    }
    private fun hasEditor() = inputStarted && currentInputConnection!=null
    private fun applyDisplayRequest(request: ImeControl.DisplayRequest) {
        if (request.notification && !app.settings.state.value.visibilityNotification) {
            ImeControl.requests.compareAndSet(request,null)
            scope.launch { app.settings.clearNotificationDisplay(request.mode) }
            return
        }
        if (request.notification && (!hasEditor() || currentInputEditorInfo?.packageName=="com.android.systemui" ||
            getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked)) return
        if (request.notification) {
            notificationAttemptId=request.id; notificationAttemptSession=session
            // A late/repeated explicit Show (or Hide) is idempotent.
            if (visibility.manual==request.mode) acknowledgeDisplayedNotification()
            if (ImeControl.requests.value!=request) return
        }
        chooseDisplay(request.mode,request.notification)
        if (request.notification) acknowledgeDisplayedNotification()
        else ImeControl.requests.compareAndSet(request,null)
    }
    private fun acknowledgeDisplayedNotification() {
        val req=ImeControl.requests.value?.takeIf { it.notification } ?: return
        if (notificationAttemptId!=req.id || notificationAttemptSession!=session ||
            !hasEditor() || visibility.mode!=req.mode) return
        // A call to requestShowSelf is not evidence that Android displayed the view.
        // Keep a show command across an editor restart while the shade is closing.
        val applied=when(req.mode) {
            DisplayMode.FULL -> windowShown && visibleKeyboard()!=null
            DisplayMode.HIDDEN -> !windowShown || !isInputViewShown
            else -> false
        }
        if (applied && ImeControl.requests.compareAndSet(req,null))
            scope.launch { app.settings.clearNotificationDisplay(req.mode) }
    }
    override fun onEvaluateFullscreenMode() = false
    override fun onEvaluateInputViewShown(): Boolean {
        super.onEvaluateInputViewShown()
        // This evaluates capability only; it must never open the IME window itself.
        return hasEditor() && visibility.mode != DisplayMode.HIDDEN && !(candidateHostRequested && !editorRequested)
    }
    override fun onShowInputRequested(flags: Int, configChange: Boolean): Boolean {
        if (!hasEditor()) return false
        if (configChange && !editorRequested && !candidateHostRequested) return false
        // Remember a real editing request even when physical-keyboard policy hides the keys.
        if (!configChange && !candidateHostRequested) {
            editorRequested=true
            KeyboardVisibilityNotification.restoreShowActionIfMissing(this)
        }
        return (visibility.mode != DisplayMode.HIDDEN && editorRequested) || candidateHostRequested
    }
    override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
        stopScreenshot()
        hardwarePanel.clearCursor()
        val reportedType=attribute.inputType
        // Some text editors send flags alone, omitting TYPE_CLASS_TEXT. A true TYPE_NULL
        // and classless variations stay inactive because they do not identify a rich text field.
        val type=if (reportedType!=InputType.TYPE_NULL && (reportedType and InputType.TYPE_MASK_FLAGS)==reportedType) {
            reportedType or InputType.TYPE_CLASS_TEXT
        } else reportedType
        val key=EditorKey(attribute.packageName,attribute.fieldId,reportedType,attribute.imeOptions)
        val owned=if (english) englishWord else displayedComposition()
        val same=restarting && inputStarted && editorKey==key
        if (!same) physicalShiftLetters.reset()
        val rotation=rotationComposition?.takeIf { same && it.editor==key && it.expires>=SystemClock.uptimeMillis() }
        val before=if (same && !changingConfiguration && rotation==null && owned.isNotEmpty()) runCatching {
            currentInputConnection?.getTextBeforeCursor(owned.length,0)?.toString()
        }.getOrNull() else null
        val preserve=restarting && inputStarted && editorKey==key &&
            // The framework restarts the same connection during configuration changes.
            // A synchronous client read can be temporarily empty while its layout is rebuilding.
            (changingConfiguration || owned.isEmpty() || before?.endsWith(owned)==true || rotation!=null)
        lifecycleState("start(restart=$restarting,config=$changingConfiguration,same=$same,preserve=$preserve,restore=${rotation!=null})")
        val wanted=editorRequested && (preserve || windowShown)
        displayEpoch++; displayRetry?.cancel()
        super.onStartInput(attribute,restarting)
        clearClipboardPreview()
        session++; inputStarted=type and InputType.TYPE_MASK_CLASS != InputType.TYPE_NULL
        editorSelection=editorSelection(attribute.initialSelStart,attribute.initialSelEnd)
        editorKey=if (inputStarted) key else null
        if (!preserve) clearState() else invalidateTranslation()
        if (preserve && !changingConfiguration && (owned.isNotEmpty() || rotation!=null)) {
            val origin=rotation ?: composingEnd?.let { RotationComposition(key,owned,it,SystemClock.uptimeMillis()+2000) }
            if (origin!=null) restoreComposition(origin,session)
        }
        editorRequested=inputStarted && wanted
        ImeControl.inputActive=hasEditor()
        val klass = type and InputType.TYPE_MASK_CLASS
        val variation = type and InputType.TYPE_MASK_VARIATION
        sensitive = (klass == InputType.TYPE_CLASS_TEXT && variation in setOf(InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)) ||
            (klass == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        numeric = klass == InputType.TYPE_CLASS_NUMBER || klass == InputType.TYPE_CLASS_PHONE || klass == InputType.TYPE_CLASS_DATETIME
        val addressField = klass == InputType.TYPE_CLASS_TEXT && variation in setOf(InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_URI)
        val asciiRequested = attribute.imeOptions and EditorInfo.IME_FLAG_FORCE_ASCII != 0
        val privateMode = attribute.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0
        forceAsciiInput = sensitive || numeric || addressField || asciiRequested
        asciiPunctuation = forceAsciiInput || privateMode
        // Editors may provide their own completions. Kana-to-kanji conversion still
        // needs local candidates to turn the composing reading into Japanese text.
        japaneseConversionAllowed = inputStarted && !sensitive && klass == InputType.TYPE_CLASS_TEXT
        predictionsAllowed = japaneseConversionAllowed && type and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS == 0
        learningAllowed = predictionsAllowed && !asciiPunctuation
        contextAllowed = predictionsAllowed && !addressField
        if (!preserve) {
            english = settings.initialEnglish || sensitive || numeric || addressField
            shift=0; symbolPage=null
        }
        detectHardware(); rebuild(); refreshCandidates()
        val initialRequest=if (hasEditor()) ImeControl.requests.value else null
        initialRequest?.let(::applyDisplayRequest)
        val startedSession=session; val startedCommand=displayEpoch
        if (hasEditor() && initialRequest==null) scope.launch {
            app.settings.awaitLoaded()
            if (hasEditor() && session==startedSession && displayEpoch==startedCommand) {
                val pending=app.settings.readNotificationDisplay()
                if (pending!=null && hasEditor() && session==startedSession && displayEpoch==startedCommand &&
                    ImeControl.requests.value==null) ImeControl.request(pending,notification=true)
            }
        }
        publishVisibility()
        if (hasEditor()) KeyboardVisibilityNotification.restoreShowActionIfMissing(this)
        requestCandidateCursor()
        Handler(Looper.getMainLooper()).post { if (session==startedSession) applyVisibility(false) }
    }
    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info,restarting)
        if (hasEditor() && visibility.mode!=DisplayMode.HIDDEN) editorRequested=true
        rebuild(); refreshCandidates(); publishVisibility(); captureClipboard(); refreshClipboardPreview(); refreshScreenshot()
        scheduleReconversion()
    }
    private fun requestCandidateCursor() {
        if (japaneseConversionAllowed) runCatching {
            val mode=InputConnection.CURSOR_UPDATE_IMMEDIATE or InputConnection.CURSOR_UPDATE_MONITOR
            val connection=currentInputConnection
            if (Build.VERSION.SDK_INT<33 || connection?.requestCursorUpdates(mode,
                    InputConnection.CURSOR_UPDATE_FILTER_INSERTION_MARKER or InputConnection.CURSOR_UPDATE_FILTER_EDITOR_BOUNDS)!=true) {
                connection?.requestCursorUpdates(mode)
            }
        }
    }

    override fun onFinishInput() {
        physicalShiftLetters.reset()
        lifecycleState("finish")
        clearClipboardPreview()
        stopScreenshot()
        runCatching { currentInputConnection?.requestCursorUpdates(0) }
        commitComposition(); finishEnglish()
        currentInputConnection?.finishComposingText()
        editorSelection=null; clearState(); inputStarted=false; editorKey=null; editorRequested=false
        ImeControl.inputActive=false; session++; displayEpoch++; displayRetry?.cancel(); publishVisibility()
        super.onFinishInput()
    }
    override fun onUnbindInput() {
        lifecycleState("unbind")
        clearClipboardPreview()
        stopScreenshot()
        // The old connection can outlive its client; never let a delayed show use it.
        inputStarted=false; editorKey=null; editorRequested=false; editorSelection=null; ImeControl.inputActive=false
        session++; displayEpoch++; displayRetry?.cancel(); clearState(); applyVisibility(false)
        super.onUnbindInput()
    }
    override fun onDestroy() {
        stopScreenshot()
        clipboardManager.removePrimaryClipChangedListener(clipboardListener)
        routeDisplays.unregisterDisplayListener(routeDisplayListener)
        closeHardwarePanel()
        translator.close(); scope.cancel(); ImeControl.inputActive=false; inputStarted=false; windowShown=false; publishVisibility()
        super.onDestroy()
    }
    override fun onConfigurationChanged(newConfig: Configuration) {
        val owned=if (english) englishWord else displayedComposition()
        val key=editorKey; val end=composingEnd
        if (hasEditor() && !sensitive && owned.isNotEmpty() && key!=null && end!=null && end>=owned.length &&
            (rotationComposition?.expires ?: 0)<SystemClock.uptimeMillis()) {
            rotationComposition=RotationComposition(key,owned,end,SystemClock.uptimeMillis()+rotationRestoreWindow)
        }
        changingConfiguration=true
        try {
            hardwarePanel.clearCursor()
            // The framework restores only the UI that the OS was actually showing.
            super.onConfigurationChanged(newConfig)
            detectHardware(); rebuild(); applyVisibility(false)
            if (windowShown) showHardwareCandidates()
        } finally { changingConfiguration=false }
    }
    private fun hardwareChanged() {
        val connected=visibility.connected
        detectHardware(); rebuild()
        // Mouse/device updates are not text-entry requests. Resume only an ongoing editing session.
        applyVisibility(connected && !visibility.connected && hasEditor() && editorRequested)
    }
    private fun detectHardware() {
        val remembered = if (settings.rememberManual) runCatching { DisplayMode.valueOf(settings.savedManual ?: "") }.getOrNull() else null
        visibility.connectionChanged(app.hardwareKeyboardConnected.value,remembered)
    }
    private fun chooseDisplay(mode: DisplayMode,fromNotification: Boolean=false) {
        if (!fromNotification) {
            ImeControl.requests.value?.takeIf { it.notification }?.let { ImeControl.requests.compareAndSet(it,null) }
            scope.launch { app.settings.clearNotificationDisplay() }
        }
        displayEpoch++; displayRetry?.cancel()
        hardwareCandidates=false; closeHardwarePanel(true)
        visibility.manual=mode
        if (mode!=DisplayMode.HIDDEN && hasEditor()) editorRequested=true
        if (settings.rememberManual && visibility.connected) scope.launch { app.settings.set(Prefs.savedManual, mode.name) }
        rebuild(); applyVisibility(true)
        if (mode==DisplayMode.FULL && hasEditor()) {
            val epoch=displayEpoch; val editorSession=session
            displayRetry=scope.launch {
                // A hide animation or notification shade may still be closing.
                // Retry every manual show with official APIs; a newer command cancels this job.
                for (wait in listOf(180L,350L,650L)) {
                    delay(wait)
                    if (!hasEditor() || session!=editorSession || displayEpoch!=epoch || !editorRequested || visibility.mode!=DisplayMode.FULL) break
                    if (ownHidePending) continue
                    if (SystemClock.uptimeMillis()<ownHideSettlesAt) continue
                    if (windowShown && visibleKeyboard()!=null && !ownHidePending) { acknowledgeDisplayedNotification(); break }
                    applyVisibility(true)
                }
            }
        }
    }
    private fun applyVisibility(request: Boolean) {
        updateCaptionVisibility()
        // Settings writes can arrive after Space has opened the zero-height candidate host.
        // Keep that host until an explicit display change or the input session releases it.
        val active=hasEditor()
        val candidateHost=active && candidateHostRequested && (visibility.mode==DisplayMode.HIDDEN || !editorRequested)
        updatingVisibility=true
        try { setCandidatesViewShown(candidateHost); updateInputViewShown() }
        finally { updatingVisibility=false }
        if (!active || (visibility.mode == DisplayMode.HIDDEN && !candidateHost)) {
            if (!ownHidePending && (windowShown || isInputViewShown)) {
                ownHidePending=true
                ownHideSettlesAt=SystemClock.uptimeMillis()+350
                requestHideSelf(0)
            }
        } else if (request && editorRequested && !ownHidePending && SystemClock.uptimeMillis()>=ownHideSettlesAt) {
            if (Build.VERSION.SDK_INT >= 28) requestShowSelf(0) else showLegacy()
        }
        publishVisibility()
    }
    @Suppress("DEPRECATION")
    private fun showLegacy() { window?.window?.attributes?.token?.let { getSystemService(InputMethodManager::class.java).showSoftInputFromInputMethod(it,0) } }
    private fun rebuild() { ui?.rebuild(settings,english,shift,visibility.mode,symbolPage,sensitive) }
    private fun feedback(view: View) {
        if (settings.vibration) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING)
        if (settings.sound) getSystemService(AudioManager::class.java).playSoundEffect(AudioManager.FX_KEY_CLICK,0.3f)
    }
    private fun invalidateTranslation(keepSymbols: Boolean=false) {
        cancelReconversion()
        clipboardShowing=false
        revision++; translationJob?.cancel(); translationJob=null; variantJob?.cancel(); variantJob=null; ui?.hideTranslation(keepSymbols)
    }
    private fun resetVariant() { variantJob?.cancel(); variantJob=null; variant=null; verifiedEnglishVariant=null }
    private fun clearState() {
        compositionRestoreJob?.cancel(); compositionRestoreJob=null
        rotationComposition=null; composingEnd=null
        hardwareCandidates=false; hardwareComposition=false; closeHardwarePanel(true); hardwarePanel.clearCursor()
        committedTail=null; continuationCandidates=false
        candidateJob?.cancel(); candidateQuery=null; candidateLoading=false; requestedReading=""; requestedLimit=0
        invalidateTranslation(); resetVariant(); composer.clear(); englishWord=""; candidates=emptyList(); candidateRecords=emptyList(); candidateLists=CandidateLists(); resetConversion()
        ui?.googleComposition(null)
        ui?.conversionRange(null,null)
        ui?.candidates(CandidateLists(),-1,{})
    }
    private fun resetConversion() { selected=-1; converting=false; hardwareCandidates=false; conversionSession=null }

    private fun refreshConversionStep(preferred: Candidate? = null) {
        selected=-1
        refreshCandidates()
        val restored=preferred?.let { choice -> candidateRecords.indexOfFirst { it.text==choice.text && it.leading==choice.leading } } ?: -1
        selected=if (restored>=0) restored else if (candidateRecords.isNotEmpty()) 0 else -1
        syncComposition()
    }

    private fun resizeConversion(step: Int) {
        if (!hasEditor() || !converting || sensitive || !japaneseConversionAllowed ||
            variant!=null || conversionSession?.resizePrefix(step)!=true) return
        hardwareMode=CandidateMode.ALL
        refreshConversionStep()
    }
    private fun cancelConversionStep() {
        if (conversionSession?.cancelPrefix()==true) { refreshConversionStep(); return }
        val choice=conversionSession?.undo()
        if (choice!=null) refreshConversionStep(choice)
        else { resetConversion(); syncComposition() }
    }
    private fun refreshCandidates() {
        if (reconversion!=null) { showCandidates(); return }
        continuationCandidates=false
        if (japaneseConversionAllowed && !english && !composer.isEmpty &&
            (converting || settings.japanesePrediction && (!hardwareComposition || hardwarePredictionOpen))) {
            val manualHead=conversionSession?.selectedPrefix
            val reading=manualHead ?: conversionSession?.remainingReading ?: composer.reading
            val accepted=conversionSession?.lastAccepted
            if (requestedReading!=reading) { requestedReading=reading; requestedLimit=maxOf(64,settings.candidateCount) }
            val query=CandidateQuery(reading,if (converting && accepted==null && manualHead==null) composer.alternateReading else null,
                !converting && predictionsAllowed && settings.japanesePrediction,
                maxOf(settings.candidateCount,requestedLimit),settings.dictionary,conversion,
                if (app.settings.isLoaded && settings.learningEnabled && learningAllowed) app.learning.state.value else LearningSnapshot(),
                app.semanticDictionary.lexicon.value,app.symbols.entries.value,
                (accepted ?: committedTail?.word).takeIf { contextAllowed },
                app.expressions.entries.value,settings.emojiPrediction,settings.facePrediction,
                converting && manualHead==null,accepted?.evidence?.rightPos ?: 0,manualHead,conversionSession?.preserveRemainder==true)
            if (candidateQuery!=query || (converting && candidateLoading)) {
                val retain=candidateQuery?.let { it.reading==query.reading && it.alternateReading==query.alternateReading &&
                    it.prediction==query.prediction && it.includeLeading==query.includeLeading &&
                    it.previousRight==query.previousRight && it.preserveRemainder==query.preserveRemainder }==true
                candidateJob?.cancel(); candidateQuery=query; candidateLoading=false
                if (converting && query.limit<=100) {
                    // Space/Enter stays ordered even when pressed immediately after typing.
                    setCandidateRecords(personalized(query))
                } else {
                    if (!retain) setCandidateRecords(if (converting) personalized(query.copy(limit=64)) else CandidateLists())
                    candidateLoading=true
                    candidateJob=scope.launch {
                        delay(12)
                        val values=withContext(Dispatchers.Default) { personalized(query) }
                        if (candidateQuery==query && inputStarted && !sensitive) {
                            setCandidateRecords(values); candidateLoading=false; showCandidates()
                        }
                    }
                }
            }
        } else {
            candidateJob?.cancel(); candidateQuery=null; candidateLoading=false; requestedReading=""; requestedLimit=0
            val tail=committedTail
            val next=if (contextAllowed && inputStarted && !english && composer.isEmpty && settings.japanesePrediction && tail!=null && validTail(tail)) {
                continuationCandidates=true
                JapaneseCandidates.next(tail.word,
                    if (settings.learningEnabled && learningAllowed) app.learning.state.value.continuations else emptyList(),
                    conversion, app.semanticDictionary.lexicon.value, settings.candidateCount)
            } else emptyList()
            setCandidateRecords(if (predictionsAllowed && english && settings.englishPrediction) {
                val words=EnglishPrediction.candidates(englishWord,10_000).map { Candidate(it,it.lowercase()) }
                (words.take(5)+app.expressions.entries.value.find(englishWord,true,true,settings.emojiPrediction,settings.facePrediction)+words.drop(5))
                    .distinctBy { it.text }
            } else next)
        }
        showCandidates()
    }
    private fun personalized(query: CandidateQuery): CandidateLists {
        fun generate(reading: String, includeLeading: Boolean) = JapaneseCandidates.generate(
            reading, query.prediction, query.limit, query.engine, query.learning.entries, query.learning.continuations,
            query.semantic, query.symbols, query.expressions, query.emoji, query.face, query.context,
            includeLeading=includeLeading,previousRight=query.previousRight,
        )
        val primary=generate(query.reading,query.includeLeading)
        query.manualHead?.let { head ->
            // Constrain the whole candidate to the selected source prefix. Never consume
            // the suffix or convert an already-shortened leading suggestion as if it were exact.
            val normalized=Personalization.normalizeComposition(head)
            val choices=(primary.exact+primary.all).asSequence()
                .filter { it.leading==null && it.directlyMatches(head) }
                .plus(Candidate(head,normalized))
                .distinctBy { it.text }.take(query.limit)
                .map { it.copy(leading=LeadingSpan(normalized)) }.toList()
            return CandidateLists(all=choices,exact=choices)
        }
        if (query.preserveRemainder)
            return ConversionSession.withLiteralRemainderFirst(primary,query.reading,query.limit)
        val alternative=query.alternateReading?.let { generate(it,false) } ?: return primary
        fun combine(base: List<Candidate>) = mergeCandidates(
            base.take(3)+alternative.exact.take(3)+base.drop(3)+alternative.exact.drop(3)
        ).take(query.limit)
        return primary.copy(all=combine(primary.all),exact=combine(primary.exact))
    }
    private fun setCandidateRecords(values: List<Candidate>) {
        setCandidateRecords(CandidateLists(values,
            values.filter { english && it.directlyMatches(englishWord) },
            values.filter { it.kind == CandidateKind.EMOJI }, values.filter { it.kind == CandidateKind.FACE }))
    }
    private fun setCandidateRecords(lists: CandidateLists) {
        candidateLists = lists
        val mode=if (converting || hardwareCandidates && !continuationCandidates) hardwareMode else CandidateMode.ALL
        val values=mode.candidates(lists)
        if (values===candidateRecords) return
        val chosen=candidateRecords.getOrNull(selected)
        candidateRecords=values
        candidates=values.map { it.text }
        if (chosen!=null) selected=values.indexOfFirst { it.text==chosen.text && it.leading==chosen.leading }
    }
    private fun showCandidates() {
        if (!hardwareCandidates && !converting) hardwareMode=CandidateMode.ALL
        setCandidateRecords(candidateLists)
        if (selected >= candidates.size) selected=-1
        val canExpand=candidateQuery?.let { it.limit<10000 && candidates.size>=it.limit }==true
        ui?.googleComposition(variant?.takeIf { it.googlePowered }?.text)
        val reading=reconversion?.text ?: if (english) englishWord else conversionSession?.remainingReading ?: composer.reading
        val suppressHostCopy=hardwareCandidates && window?.window?.let { host ->
            activeRouteDisplays.any { it!=imeDisplayId(host) }
        }==true
        val shown=if (suppressHostCopy) CandidateLists() else candidateLists
        val editorSession=session
        val inlineSelection=if (candidateRecords===shown.all) selected else candidateRecords.getOrNull(selected)?.let { choice ->
            shown.all.indexOfFirst { it.text==choice.text && it.leading==choice.leading }
        } ?: -1
        val range=conversionSession?.takeIf { converting && !sensitive && !english && variant==null && it.canResize }
        ui?.conversionRange(range?.remainingReading,range?.selectedPrefix,range?.canShorten==true)
        ui?.candidates(shown,inlineSelection,{ candidate ->
            if (session==editorSession && candidateLists===shown) commitCandidate(candidate)
        },!suppressHostCopy && canExpand,!suppressHostCopy && candidateLoading,if (suppressHostCopy) "" else reading)
        showHardwareCandidates()
    }
    private fun canLoadMoreHardwareCandidates() = !candidateLoading &&
        (hardwareMode==CandidateMode.ALL || hardwareMode==CandidateMode.EXACT) &&
        candidateQuery?.let { it.limit<10000 && candidateRecords.size>=it.limit }==true

    private fun chooseHardwareMode(mode: CandidateMode) {
        if (!hardwareCandidates || !hasEditor() || continuationCandidates || mode==hardwareMode) return
        hardwareMode=mode
        selected=-1
        setCandidateRecords(candidateLists)
        if (converting) {
            if (candidates.isNotEmpty()) selected=0
            syncComposition()
        } else showCandidates()
    }

    private fun showHardwareCandidates() {
        val needsCandidateHost=visibility.mode==DisplayMode.HIDDEN || !editorRequested
        if (!hardwareCandidates || !hasEditor() || sensitive || english || !japaneseConversionAllowed ||
            (continuationCandidates && selected !in candidates.indices) ||
            (!converting && !continuationCandidates && !hardwarePredictionOpen && reconversion==null) || candidateLists.all.isEmpty()) {
            val thinHost=needsCandidateHost && settings.hideImeCaption
            closeHardwarePanel(releaseHost=thinHost && (!hardwareCandidates || !hasEditor() || !candidateLoading))
            return
        }
        val imeWindow=window?.window ?: return
        val title=when {
            reconversion!=null -> "再変換候補"
            continuationCandidates -> "続きの予測"
            hardwarePredictionOpen -> "入力中の予測"
            conversionSession?.selectedPrefix!=null -> "変換範囲：〔${conversionSession?.selectedPrefix}〕"
            else -> "変換候補"
        }
        val mode=hardwareMode.takeUnless { continuationCandidates || reconversion!=null }
        val hostId=imeDisplayId(imeWindow)
        val otherScreen=activeRouteDisplays.any { it!=hostId }
        val info=currentInputEditorInfo
        // For our own editor, the active input connection can vouch for its actual app window.
        // No accessibility permission or arbitrary app token is needed for this case.
        val verifiedEditor=if (otherScreen && info!=null && CandidateEditor.isTarget(info,packageName))
            CandidateEditor.focused(info) else null
        if (verifiedEditor!=null) {
            val editor=verifiedEditor
            watchHardwareEditor(editor)
            releaseCandidateHost()
            val top=if (editor.display?.displayId==hostId) visibleKeyboard()?.let { view ->
                IntArray(2).also(view::getLocationOnScreen)[1]
            } else null
            hardwarePanel.show(editor.editorWindow,candidateRecords,selected,title,mode,
                keyboardTop=top,thinHost=false,canLoadMore=canLoadMoreHardwareCandidates(),localEditor=editor)
            return
        }
        watchHardwareEditor(null)
        if (otherScreen && (Build.VERSION.SDK_INT<30 || ExternalCandidateService.active==null || info?.packageName==null)) {
            // The IMF window and CursorAnchorInfo alone do not identify a third-party editor display.
            // Keep keys/composition operational without echoing candidates on the wrong screen.
            closeHardwarePanel(releaseHost=true)
            return
        }
        var verifiedHostField:Rect?=null
        var verifiedHostCaret:Rect?=null
        if (Build.VERSION.SDK_INT>=30) {
            val access=ExternalCandidateService.active
            val editorPackage=currentInputEditorInfo?.packageName
            if (access!=null && editorPackage!=null) {
                val destination=runCatching { access.destination(editorPackage,imeDisplayId(imeWindow)) }
                    .getOrDefault(ExternalCandidateService.Destination.Unresolved)
                when (destination) {
                    is ExternalCandidateService.Destination.External -> {
                        releaseCandidateHost()
                        runCatching {
                            hardwarePanel.showExternal(access.overlayOn(destination.display),destination,
                                candidateRecords,selected,title,mode,canLoadMoreHardwareCandidates())
                        }.onFailure { hardwarePanel.dismiss() }
                        return
                    }
                    ExternalCandidateService.Destination.Unresolved -> {
                        // An ambiguous focus report must not send candidates to the phone.
                        closeHardwarePanel(releaseHost=true)
                        return
                    }
                    is ExternalCandidateService.Destination.OnImeDisplay -> {
                        verifiedHostField=destination.field
                        verifiedHostCaret=destination.caret
                    }
                    ExternalCandidateService.Destination.Ime -> Unit
                }
            }
        }
        if (needsCandidateHost && !candidateHostRequested) {
            if (SystemClock.uptimeMillis()<ownHideSettlesAt) {
                retryCandidateHost()
                return
            }
            candidateHostRequested=true
            updateCaptionVisibility()
            setCandidatesViewShown(true)
            // An earlier requestHideSelf can leave the client's IME surface hidden.
            if (Build.VERSION.SDK_INT>=28) requestShowSelf(0) else showLegacy()
        }
        val top=visibleKeyboard()?.let { view -> IntArray(2).also(view::getLocationOnScreen)[1] }
        hardwarePanel.show(imeWindow,candidateRecords,selected,title,mode,top,
            needsCandidateHost && settings.hideImeCaption,canLoadMoreHardwareCandidates(),
            verifiedEditor=verifiedHostField,verifiedCaret=verifiedHostCaret)
    }
    private fun retryCandidateHost() {
        if (candidateHostRetry?.isActive==true) return
        val editorSession=session
        candidateHostRetry=scope.launch {
            delay((ownHideSettlesAt-SystemClock.uptimeMillis()).coerceAtLeast(1))
            candidateHostRetry=null
            if (session==editorSession && hardwareCandidates) showHardwareCandidates()
        }
    }

    private fun closeHardwarePanel(releaseHost: Boolean=false) {
        watchHardwareEditor(null); hardwarePanel.dismiss()
        if (releaseHost) releaseCandidateHost()
    }
    private fun watchHardwareEditor(editor: CandidateEditor?) {
        if (hardwareEditor===editor) return
        hardwareEditor?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(localEditorPreDraw)
        hardwareEditor=editor
        editor?.viewTreeObserver?.takeIf { it.isAlive }?.addOnPreDrawListener(localEditorPreDraw)
    }

    private fun releaseCandidateHost() {
        candidateHostRetry?.cancel()
        if (!candidateHostRequested) return
        candidateHostRequested=false
        val wasUpdating=updatingVisibility
        updatingVisibility=true
        try { setCandidatesViewShown(false) }
        finally { updatingVisibility=wasUpdating }
        if (unclippedImeHeight!=null && windowShown && !ownHidePending &&
            (visibility.mode==DisplayMode.HIDDEN || !editorRequested)) {
            ownHidePending=true
            ownHideSettlesAt=SystemClock.uptimeMillis()+350
            requestHideSelf(0)
        }
        updateCaptionVisibility()
    }

    @Suppress("DEPRECATION")
    private fun imeDisplayId(window: Window) = window.decorView.display?.displayId ?: window.windowManager.defaultDisplay.displayId

    override fun onUpdateCursorAnchorInfo(info: CursorAnchorInfo) {
        super.onUpdateCursorAnchorInfo(info)
        if (!hasEditor()) return
        val imeWindow=window?.window ?: return
        // The Android IME host may not be attached yet when the first anchor arrives.
        hardwarePanel.cursor(info,imeWindow)
        showHardwareCandidates()
    }
    private fun moreCandidates(all: Boolean=false) {
        if ((!all && candidateLoading) || composer.isEmpty || sensitive || english || requestedLimit>=10000) return
        requestedLimit=if (all) 10000 else (maxOf(requestedLimit,settings.candidateCount)+1000).coerceAtMost(10000)
        refreshCandidates()
    }
    private fun syncComposition() {
        if (compositionRestoreJob?.isActive!=true) {
            currentInputConnection?.setComposingText(displayedComposition(),1)
            rememberComposingEnd()
        }
        refreshCandidates()
    }
    private fun displayedComposition(): String {
        variant?.let { return it.text }
        val choice=if (converting) candidateRecords.getOrNull(selected) else null
        return conversionSession?.preview(choice) ?: choice?.text ?: composer.text
    }
    private fun cursorPosition(): Int? = runCatching {
        val connection=currentInputConnection ?: return@runCatching null
        if (Build.VERSION.SDK_INT>=31) {
            val around=connection.getSurroundingText(0,0,0)
            if (around!=null && around.offset>=0 && around.selectionStart==around.selectionEnd)
                return@runCatching around.offset+around.selectionEnd
        }
        val extracted=connection.getExtractedText(ExtractedTextRequest().apply { hintMaxChars=1; hintMaxLines=1 },0)
        if (extracted!=null && extracted.selectionStart==extracted.selectionEnd) extracted.startOffset+extracted.selectionEnd else null
    }.getOrNull()
    private fun validTail(tail: CommittedTail,composing: String=""): Boolean = runCatching {
        val connection=currentInputConnection ?: return@runCatching false
        if (!connection.getSelectedText(0).isNullOrEmpty()) return@runCatching false
        val suffix=tail.word.text+composing
        val position=cursorPosition()
        tail.position!=null && position!=null && position==tail.position+composing.length &&
            connection.getTextBeforeCursor(suffix.length,0)?.toString()==suffix
    }.getOrDefault(false)
    private fun confirmed(candidate: Candidate,previous: CommittedTail?,learn: Boolean,
        choices: List<Candidate> = listOf(candidate)) {
        if (learn && learningAllowed && settings.learningEnabled && !sensitive && !numeric && !english) {
            val generation=app.learning.generation
            val engine=conversion as? DictionaryConversionEngine
            val semantic=app.semanticDictionary.lexicon.value
            val symbolEntries=app.symbols.entries.value
            val expressions=app.expressions.entries.value
            scope.launch(Dispatchers.Default) {
                fun units(word: Candidate): List<Candidate> {
                    val reading = Personalization.normalize(word.reading)
                    if (SymbolCandidates.contains(symbolEntries,reading,word.text) ||
                        SymbolCandidates.contains(expressions.symbols,reading,word.text))
                        return listOf(word)
                    val parts=engine?.learningUnits(word.reading,word.text,semantic).orEmpty()
                    if (parts.isNotEmpty()) return parts
                    return if (word.text in expressions.words[reading].orEmpty() ||
                        word.evidence?.reason in setOf(CandidateReason.EXPRESSION_EXACT, CandidateReason.EXPRESSION_MEANING) ||
                        word.text in SemanticConversion.equivalents(semantic,word.reading,word.reading) ||
                        SemanticConversion.isAttestedLatinMeaning(word,semantic,engine) ||
                        PhrasePrediction.candidates(word.reading,false).any { it.text == word.text }) listOf(word) else emptyList()
                }
                val groups=choices.map(::units)
                val term=Personalization.confirmedTerm(candidate.reading,candidate.text,groups)
                var before=previous?.let { units(it.word).lastOrNull() }
                if (generation==app.learning.generation && settings.learningEnabled) {
                    if (term!=null) { app.learning.record(term.reading,term.text,generation); return@launch }
                    for (group in groups) {
                        for (word in group) {
                            app.learning.record(word.reading,word.text,generation)
                            before?.let { app.learning.recordContinuation(it.text,word.reading,word.text,generation) }
                            before=word
                        }
                        if (group.isEmpty()) before=null
                    }
                }
            }
        }
        committedTail=if (contextAllowed && !english && NextWordPrediction.validContext(candidate.text))
            CommittedTail(candidate,cursorPosition()) else null
    }
    private fun commitCandidateText(text: String, placeInsidePair: Boolean=true): Boolean {
        val connection=currentInputConnection ?: return false
        if (!placeInsidePair || !SymbolCandidates.isBracketPair(text)) return connection.commitText(text,1)
        connection.beginBatchEdit()
        try {
            if (!connection.commitText(text,1)) return false
            // Check the inserted pair before moving, since the editor may filter input.
            if (connection.getTextBeforeCursor(text.length,0)?.toString()==text) {
                val end=cursorPosition()
                if (end!=null && end>=text.length) connection.setSelection(end-1,end-1)
                else sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_LEFT)
            }
            return true
        } finally { connection.endBatchEdit() }
    }
    private fun commitComposition(learn: Boolean=false,placeInsidePair: Boolean=learn) {
        compositionRestoreJob?.cancel(); compositionRestoreJob=null
        rotationComposition=null; composingEnd=null
        hardwareCandidates=false
        if (!composer.isEmpty) {
            val choice=if (converting) candidateRecords.getOrNull(selected) else null
            val stage=conversionSession
            val candidate=variant?.let { Candidate(it.text,it.reading) } ?: when {
                stage?.hasAcceptedParts==true || choice?.leading!=null -> Candidate(displayedComposition(),composer.reading)
                else -> choice ?: Candidate(composer.reading,composer.reading)
            }
            val learnVariant=variant!=null && variant===verifiedEnglishVariant
            val learned=if (learnVariant) listOf(candidate) else stage?.accepted.orEmpty()+listOfNotNull(choice?.takeIf { it.leading==null })
            val previous=committedTail?.takeIf { validTail(it,displayedComposition()) }
            if (commitCandidateText(candidate.text,placeInsidePair && variant==null && converting && selected in candidateRecords.indices)) {
                if (variant?.googlePowered==true) committedTail=null
                else confirmed(candidate,previous,learn && (variant==null || learnVariant) && learned.isNotEmpty(),learned)
            }
        }
        resetVariant(); composer.clear(); resetConversion(); refreshCandidates()
    }
    private fun commitCandidate(index: Int) {
        candidateRecords.getOrNull(index)?.let(::commitCandidate)
    }
    private fun commitCandidate(candidate: Candidate) {
        if (!hasEditor()) return
        reconversion?.let { request -> commitReconversion(request,candidate.text); return }
        val stage=conversionSession
        if (candidate.leading!=null) {
            if (stage?.accept(candidate)==true) {
                invalidateTranslation()
                refreshConversionStep()
            }
            return
        }
        compositionRestoreJob?.cancel(); compositionRestoreJob=null
        rotationComposition=null; composingEnd=null
        hardwareCandidates=false
        if (continuationCandidates) {
            val tail=committedTail
            if (tail==null || !validTail(tail) || !composer.isEmpty) { committedTail=null; refreshCandidates(); return }
            invalidateTranslation()
            if (commitCandidateText(candidate.text)) confirmed(candidate,tail,true)
            resetConversion(); refreshCandidates(); return
        }
        val composing=displayedComposition()
        invalidateTranslation()
        resetVariant()
        if (english) {
            // English prediction owns a composing span, so no unrelated committed text is removed.
            commitCandidateText(candidate.text); englishWord=""
        } else {
            val previous=committedTail?.takeIf { validTail(it,composing) }
            val result=if (stage?.hasAcceptedParts==true) Candidate(stage.preview(candidate),stage.originalReading) else candidate
            if (commitCandidateText(result.text))
                confirmed(result,previous,true,stage?.accepted.orEmpty()+candidate)
            else if (stage?.hasAcceptedParts==true) { showCandidates(); return }
            composer.clear()
        }
        resetConversion(); refreshCandidates()
    }
    private fun type(key: String, physical: Boolean=false) {
        if (!hasEditor()) return
        val value = if (key == "!" || key == "?") {
            val composing = when {
                english -> englishWord
                converting || variant != null -> displayedComposition()
                else -> composer.reading
            }
            SentencePunctuation.resolve(key, composing, !english, asciiPunctuation) {
                runCatching { currentInputConnection?.getTextBeforeCursor(SentencePunctuation.CONTEXT_LENGTH, 0) }.getOrNull()
            }
        } else key
        hardwareCandidates=false
        invalidateTranslation()
        if (sensitive || numeric) { currentInputConnection?.commitText(value,1); return }
        if (english) {
            if (value.all { it.isLetter() || it == '\'' } && predictionsAllowed && settings.englishPrediction) {
                englishWord += value
                if (compositionRestoreJob?.isActive!=true) currentInputConnection?.setComposingText(englishWord,1)
            } else { finishEnglish(); currentInputConnection?.commitText(value,1) }
        } else {
            if (converting || variant!=null) commitComposition(placeInsidePair=true)
            committedTail?.let { if (composer.isEmpty && !validTail(it)) committedTail=null }
            composer.append(value); resetConversion()
            hardwareComposition=physical
            if (compositionRestoreJob?.isActive!=true) currentInputConnection?.setComposingText(composer.text,1)
        }
        if (compositionRestoreJob?.isActive!=true) rememberComposingEnd()
        refreshCandidates()
    }
    private fun restoreComposition(origin: RotationComposition,editorSession: Long) {
        compositionRestoreJob?.cancel()
        compositionRestoreJob=scope.launch {
            // The client's replacement connection may not yet accept commands inside onStartInput.
            for (wait in listOf(16L,32L,64L,128L,256L,350L,500L,750L)) {
                delay(wait)
                if (session!=editorSession || !hasEditor() || editorKey!=origin.editor || sensitive) return@launch
                if (SystemClock.uptimeMillis()>origin.expires) { clearState(); return@launch }
                val connection=currentInputConnection ?: return@launch
                val owned=if (english) englishWord else displayedComposition()
                val end=cursorPosition() ?: continue
                if (!connection.getSelectedText(0).isNullOrEmpty()) { clearState(); return@launch }
                val before=connection.getTextBeforeCursor(origin.text.length+owned.length,0)?.toString() ?: continue
                val start=origin.end-origin.text.length
                val original=when {
                    end==origin.end && before.endsWith(origin.text) -> origin.text
                    owned.isNotEmpty() && end==start+owned.length && before.endsWith(owned) -> owned
                    // A key may have reached the replacement client before its restart callback.
                    // Both adjacent pieces must be our known unconfirmed text at the known cursor.
                    owned.isNotEmpty() && end==origin.end+owned.length && before.endsWith(origin.text+owned) -> origin.text+owned
                    else -> continue
                }
                connection.beginBatchEdit()
                val restored=try {
                    if (!connection.setComposingRegion(end-original.length,end)) false
                    else if (owned!=original) connection.setComposingText(owned,1) else true
                } finally { connection.endBatchEdit() }
                if (restored) {
                    composingEnd=end-original.length+owned.length; rotationComposition=null
                    lifecycleState("composition-restored"); return@launch
                }
            }
            // Unverifiable or unsupported clients must not receive old text on a later key.
            if (session==editorSession) clearState()
        }
    }
    private fun rememberComposingEnd() { composingEnd=if (!composer.isEmpty || englishWord.isNotEmpty()) cursorPosition() else null }
    private fun finishEnglish() { if (englishWord.isNotEmpty()) { compositionRestoreJob?.cancel(); compositionRestoreJob=null; rotationComposition=null; composingEnd=null; currentInputConnection?.commitText(englishWord,1) }; englishWord=""; refreshCandidates() }
    private fun switchMode(toEnglish: Boolean = !english) {
        invalidateTranslation(); commitComposition(); committedTail=null; finishEnglish(); english=toEnglish; shift=0; resetConversion(); rebuild(); refreshCandidates()
    }
    private fun space(physical: Boolean=false) {
        if (physical && requestHardwareReconversion()) return
        invalidateTranslation()
        resetVariant()
        if (english || sensitive || numeric || composer.isEmpty) {
            committedTail=null
            finishEnglish()
            val blank=if (physical && !english && !forceAsciiInput) "　" else " "
            currentInputConnection?.commitText(blank,1)
            refreshCandidates()
            return
        }
        if (!converting) {
            converting=true; hardwareMode=CandidateMode.ALL
            conversionSession=ConversionSession(composer.reading)
            refreshConversionStep()
            return
        } else if (candidates.isNotEmpty()) selected=(selected+1)%candidates.size
        else if (hardwareMode!=CandidateMode.ALL) {
            hardwareMode=CandidateMode.ALL; setCandidateRecords(candidateLists)
            if (candidates.isNotEmpty()) selected=0
        }
        syncComposition()
    }
    private fun enter(physical: Boolean=false,shiftPressed: Boolean=false) {
        if (physical && !shiftPressed && hardwareCandidates && reconversion!=null) {
            commitCandidate(selected)
            return
        }
        invalidateTranslation()
        val info=currentInputEditorInfo
        val action=(info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val type=info?.inputType ?: InputType.TYPE_NULL
        val variation=type and InputType.TYPE_MASK_VARIATION
        val multiline=type and InputType.TYPE_TEXT_FLAG_MULTI_LINE!=0
        val privateField=sensitive || numeric || variation in setOf(InputType.TYPE_TEXT_VARIATION_URI,InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS) ||
            action in setOf(EditorInfo.IME_ACTION_SEARCH,EditorInfo.IME_ACTION_GO,EditorInfo.IME_ACTION_NEXT,EditorInfo.IME_ACTION_PREVIOUS) ||
            (!multiline && action==EditorInfo.IME_ACTION_DONE)
        if (physical && shiftPressed && !privateField) {
            if (!composer.isEmpty) commitComposition(true)
            finishEnglish(); committedTail=null; resetConversion(); currentInputConnection?.commitText("\n",1); refreshCandidates(); return
        }
        if (continuationCandidates && selected in candidates.indices) { commitCandidate(selected); return }
        if (physical && hardwarePredictionOpen && selected in candidates.indices) { commitCandidate(selected); return }
        if (converting && candidateRecords.getOrNull(selected)?.leading!=null) { commitCandidate(selected); return }
        if (!composer.isEmpty) { commitComposition(true); return }
        committedTail=null; finishEnglish(); refreshCandidates()
        val behavior=if (physical) settings.physicalEnter else settings.screenEnter
        val newline=!privateField && (behavior=="NEWLINE" || (!physical && behavior=="SMART_NEWLINE" && (multiline || action==EditorInfo.IME_ACTION_SEND)))
        if (newline) { currentInputConnection?.commitText("\n",1); return }
        if (behavior=="ACTION" && action !in setOf(EditorInfo.IME_ACTION_NONE,EditorInfo.IME_ACTION_UNSPECIFIED)) {
            currentInputConnection?.performEditorAction(if (info?.actionLabel!=null && info.actionId!=0) info.actionId else action); return
        }
        // SEND is invoked only when the editor advertises it; raw key events never guess a send operation.
        if (physical && behavior=="SMART_SEND" && action==EditorInfo.IME_ACTION_SEND && !privateField) {
            if (currentInputConnection?.performEditorAction(EditorInfo.IME_ACTION_SEND)!=true) currentInputConnection?.commitText("\n",1)
        } else if (info?.actionLabel != null && info.actionId != 0) currentInputConnection?.performEditorAction(info.actionId)
        else if (!sendDefaultEditorAction(true) && !privateField) currentInputConnection?.commitText("\n",1)
    }
    private fun useNotesBackspace() =
        currentInputEditorInfo?.packageName == "com.samsung.android.app.notes" &&
            composer.isEmpty && englishWord.isEmpty() && variant==null && !converting

    private fun delete() {
        invalidateTranslation()
        if (hardwarePredictionOpen) resetConversion()
        if (variant!=null) { resetVariant(); resetConversion(); syncComposition(); return }
        if (converting) { cancelConversionStep(); return }
        if (!composer.isEmpty) {
            composer.delete(); currentInputConnection?.setComposingText(composer.text,1)
            if (composer.isEmpty) { hardwareCandidates=false; currentInputConnection?.finishComposingText() }
        }
        else if (englishWord.isNotEmpty()) { englishWord=englishWord.dropLast(1); currentInputConnection?.setComposingText(englishWord,1); if (englishWord.isEmpty()) currentInputConnection?.finishComposingText() }
        else {
            committedTail=null
            val ic=currentInputConnection ?: return
            // Notes owns object selections such as inserted images. A text-range edit cannot remove them.
            if (useNotesBackspace()) sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            else if (!ic.getSelectedText(0).isNullOrEmpty()) ic.commitText("",1)
            else ic.deleteSurroundingTextInCodePoints(1,0)
        }
        refreshCandidates()
    }
    private fun modifyKana() {
        if (sensitive || composer.isEmpty) return
        val s=composer.text; val last=s.last()
        val cycles=listOf("かが","きぎ","くぐ","けげ","こご","さざ","しじ","すず","せぜ","そぞ","ただ","ちぢ","つっづ","てで","とど",
            "はばぱ","ひびぴ","ふぶぷ","へべぺ","ほぼぽ","あぁ","いぃ","うぅゔ","えぇ","おぉ","やゃ","ゆゅ","よょ","わゎ")
        val cycle=cycles.firstOrNull { last in it } ?: return
        invalidateTranslation(); resetVariant(); composer.replace(s.dropLast(1)+cycle[(cycle.indexOf(last)+1)%cycle.length]); resetConversion(); syncComposition()
    }
    private fun deleteChunk() {
        if (useNotesBackspace()) {
            delete()
            return
        }
        val connection=currentInputConnection ?: return
        invalidateTranslation(); committedTail=null
        connection.beginBatchEdit()
        try {
            if (!connection.getSelectedText(0).isNullOrEmpty()) {
                connection.finishComposingText(); connection.commitText("",1)
            } else if (!composer.isEmpty || englishWord.isNotEmpty()) {
                connection.setComposingText("",1); connection.finishComposingText()
            } else if (sensitive || numeric) {
                connection.deleteSurroundingTextInCodePoints(1,0)
            } else {
                val before=connection.getTextBeforeCursor(EditingPolicy.CONTEXT_LIMIT+1,0)?.toString().orEmpty()
                val count=EditingPolicy.chunkBeforeCursor(before)
                if (count>0) connection.deleteSurroundingTextInCodePoints(count,0)
            }
            clearState()
        } finally { connection.endBatchEdit() }
        refreshCandidates()
    }
    private fun deleteBeforeCursor() {
        if (!hasEditor()) return
        val connection=currentInputConnection ?: return
        val before=selectionBounds(connection)?.let { minOf(it.first,it.second) }
        if (before==null || before<0) {
            Toast.makeText(this,"この入力欄では位置を取得できないため、一括削除できません。",Toast.LENGTH_SHORT).show()
            return
        }
        clearState()
        connection.beginBatchEdit()
        try {
            // Use the editor's current absolute position, not cached selection reports
            // or a bounded text preview. Leave the selection and its entire suffix intact.
            if (connection.finishComposingText() && before>0) connection.deleteSurroundingText(before,0)
        } finally { connection.endBatchEdit() }
        refreshCandidates()
    }
    // Clipboard history is opt-in and independent of the editor's prediction and learning flags.
    private fun clipboardEligible() = hasEditor() && !sensitive && !numeric &&
        !getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
    private fun clipboardText(clip: ClipData?): Pair<String,Boolean>? {
        if (clip==null || clip.itemCount==0) return null
        val value=clip.getItemAt(0).text?.toString()
        if (value.isNullOrEmpty() || value.length>1_000_000) return null
        return value to isPrivateClip(clip.description)
    }
    private fun isPrivateClip(description: ClipDescription) = description.timestamp==blockedClipTimestamp ||
        description.extras?.getBoolean("android.content.extra.IS_SENSITIVE",false)==true

    private fun captureClipboard(clip: ClipData?=null) {
        if (!settings.clipboardHistory || !clipboardEligible()) return
        val data=clip ?: runCatching { clipboardManager.primaryClip }.getOrNull() ?: return
        val timestamp=data.description.timestamp
        if (timestamp<=app.clipboard.clearedThrough || isPrivateClip(data.description)) return
        if (ClipboardMedia.mayContainMedia(data)) {
            captureClipboardMedia(data)
            return
        }
        val (text,markedSensitive)=clipboardText(data) ?: return
        if (!ClipboardPrivacy.retain(text,markedSensitive)) return
        if (timestamp==observedText && app.clipboard.current().any { it.text==text }) return
        val token=timestamp to text
        if (!pendingText.add(token)) return
        scope.launch {
            try {
                // A failed read/write must remain eligible at the next ordinary capture.
                if (app.clipboard.add(text,markedSensitive) {
                        !getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
                    }?.await()==true) observedText=timestamp
            } finally { pendingText.remove(token) }
        }
    }

    private fun captureClipboardMedia(clip: ClipData) {
        val timestamp=clip.description.timestamp
        if (timestamp==observedMedia || mediaCaptureJob?.isActive==true) return
        val historyEpoch=mediaHistoryEpoch
        capturingMedia=timestamp
        mediaCaptureJob=scope.launch(start=CoroutineStart.LAZY) {
            var staged: SharedMedia?=null
            try {
                val (uri,mime)=withContext(Dispatchers.IO) { app.clipboardMedia.description(clip) } ?: return@launch
                val media=app.clipboardMedia.stage(uri,mime,settings.clipboardMediaMinutes)
                staged=media
                if (settings.clipboardHistory && historyEpoch==mediaHistoryEpoch &&
                    timestamp>app.clipboard.clearedThrough) {
                    observedMedia=timestamp
                    if (rememberMedia(MediaHistoryEntry(media,null,timestamp))) staged=null
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                // Permissions can expire between reading the clipboard and staging its data.
            } finally {
                staged?.let(app.clipboardMedia::discard)
                mediaCaptureJob=null
                capturingMedia=-1L
                val latest=runCatching { clipboardManager.primaryClipDescription?.timestamp }.getOrNull()
                if (isActive && latest!=null && latest!=timestamp) captureClipboard()
            }
        }
        mediaCaptureJob?.start()
    }
    private fun clearClipboardPreview() {
        clipboardPreviewJob?.cancel()
        clipboardPreviewJob=null
        previewTimestamp=-1L
        ui?.showClipboardPreview(null,null)
    }

    private fun refreshClipboardPreview() {
        if (!windowShown || !clipboardEligible() || visibility.mode==DisplayMode.HIDDEN) return
        val description=runCatching { clipboardManager.primaryClipDescription }.getOrNull()
        val timestamp=description?.timestamp ?: -1L
        if (description==null || isPrivateClip(description)) {
            clearClipboardPreview()
            return
        }
        if (timestamp==previewTimestamp) return
        clearClipboardPreview()
        val clip=runCatching { clipboardManager.primaryClip }.getOrNull() ?: return
        if (clip.description.timestamp!=timestamp) return
        if (!ClipboardMedia.mayContainMedia(clip)) {
            val text=clipboardText(clip)?.first ?: return
            if (settings.clipboardHistory && ClipboardPrivacy.retain(text,false) && timestamp!=dismissedPreview) {
                previewTimestamp=timestamp
                ui?.showClipboardPreview(null,"貼り付け  "+text.lineSequence().first().take(38),{
                    if (clipboardEligible() && runCatching { clipboardManager.primaryClipDescription?.timestamp }.getOrNull()==timestamp) {
                        dismissedPreview=timestamp
                        clearClipboardPreview()
                        pasteText(text)
                    }
                },{ dismissedPreview=timestamp; clearClipboardPreview() })
            }
            return
        }
        previewTimestamp=timestamp
        val editorSession=session
        fun current()=previewTimestamp==timestamp && session==editorSession && windowShown && clipboardEligible() &&
            runCatching { clipboardManager.primaryClipDescription?.timestamp }.getOrNull()==timestamp
        clipboardPreviewJob=scope.launch {
            var shown=false
            try {
                val (uri,mime)=withContext(Dispatchers.IO) { app.clipboardMedia.description(clip) } ?: return@launch
                if (!current()) return@launch
                val thumbnail=app.clipboardMedia.clipboardThumbnail(uri,mime)
                if (!current()) return@launch
                val kind=when {
                    mime=="image/gif" -> "GIF"
                    mime.startsWith("video/") -> "動画"
                    else -> "画像"
                }
                if (timestamp!=dismissedPreview) {
                    shown=ui!=null
                    ui?.showClipboardPreview(thumbnail,"コピーした${kind}を貼り付け",{
                        if (current()) {
                            dismissedPreview=timestamp
                            ui?.showClipboardPreview(null,null)
                            pasteClipboardMedia(clip)
                        }
                    },{
                        dismissedPreview=timestamp
                        ui?.showClipboardPreview(null,null)
                    })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // An expired clipboard grant or quota must not interrupt typing.
            } finally {
                if (!shown && previewTimestamp==timestamp && clipboardPreviewJob===currentCoroutineContext()[Job]) previewTimestamp=-1L
            }
        }
    }

    private fun rememberMedia(entry: MediaHistoryEntry): Boolean {
        if (mediaHistory.any { it.copiedAt==entry.copiedAt }) return false
        val entries=(listOf(entry)+currentMedia()).sortedByDescending { it.copiedAt }
        mediaHistory=entries.take(settings.clipboardLimit)
        if (entry !in mediaHistory) return false
        app.clipboardMedia.saveHistory(mediaHistory)
        if (clipboardShowing) clipboardHistory()
        watchMediaExpiry(entry)
        return true
    }
    private fun watchMediaExpiry(entry: MediaHistoryEntry) {
        scope.launch {
            delay((entry.media.expires-System.currentTimeMillis()).coerceAtLeast(0L))
            mediaHistory=mediaHistory.filterNot { it.media==entry.media }
            app.clipboardMedia.saveHistory(mediaHistory)
            app.clipboardMedia.discard(entry.media)
            if (clipboardShowing) clipboardHistory()
        }
    }

    private fun pasteText(text: String) {
        val connection=currentInputConnection ?: return
        connection.beginBatchEdit()
        try {
            invalidateTranslation()
            if (connection.getSelectedText(0).isNullOrEmpty()) {
                if (!composer.isEmpty) commitComposition(false)
                finishEnglish()
            }
            clearState(); connection.finishComposingText()
            connection.commitText(text,1)
        } finally { connection.endBatchEdit() }
        refreshCandidates()
    }
    private fun pasteClipboard() {
        if (getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) return
        val data=runCatching { clipboardManager.primaryClip }.getOrNull()
        if (data!=null) captureClipboard(data)
        if (clipboardEligible() && data!=null && ClipboardMedia.mayContainMedia(data)) {
            pasteClipboardMedia(data)
            return
        }
        if (data==null && runCatching { currentInputConnection?.performContextMenuAction(android.R.id.paste) }.getOrNull()==true) return
        val clip=clipboardText(data)
        if (clip==null) { clipboardMessage("貼り付けられる文字列がありません"); return }
        pasteText(clip.first)
    }
    private fun clipboardMessage(message: String) = Toast.makeText(this,message,Toast.LENGTH_SHORT).show()

    private fun pasteClipboardMedia(clip: ClipData, screenshot: Boolean=false, onPasted: ()->Unit={}) {
        if (mediaPasteJob?.isActive==true) { clipboardMessage("メディアを準備中です"); return }
        val timestamp=clip.description.timestamp
        val saved=if (screenshot) null else currentMedia().firstOrNull { it.copiedAt==timestamp }
        if (saved!=null) {
            sendMedia(saved.media)
            return
        }
        val inputSession=session
        val inputRevision=revision
        val inputSelection=selectionEpoch
        val historyEpoch=mediaHistoryEpoch
        val connection=currentInputConnection ?: return
        val accepted=currentInputEditorInfo?.contentMimeTypes
        if (accepted.isNullOrEmpty()) { clipboardMessage("この入力欄はメディアを受け取れません。アプリの添付ボタンをお使いください"); return }
        val privateClip=screenshot || isPrivateClip(clip.description)
        fun current() = session==inputSession && revision==inputRevision && selectionEpoch==inputSelection && hasEditor() &&
            currentInputConnection===connection && !sensitive && !numeric &&
            !getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
        mediaPasteJob=scope.launch {
            var staged: SharedMedia?=null
            var delivered=false
            try {
                if (!screenshot && capturingMedia==timestamp) {
                    mediaCaptureJob?.join()
                    if (!current()) return@launch
                    currentMedia().firstOrNull { it.copiedAt==timestamp }?.let {
                        sendMedia(it.media)
                        return@launch
                    }
                }
                val (uri,mime)=withContext(Dispatchers.IO) { app.clipboardMedia.description(clip) }
                    ?: run { if (current()) clipboardMessage("コピーされた画像・動画を読み取れません。アプリから添付してください"); return@launch }
                if (!current()) return@launch
                if (!ClipboardMedia.accepts(mime,accepted)) {
                    clipboardMessage("この入力欄はこの形式を受け取れません。アプリの添付ボタンをお使いください"); return@launch
                }
                val media=app.clipboardMedia.stage(uri,mime,settings.clipboardMediaMinutes)
                staged=media
                if (!current()) return@launch
                delivered=sendMedia(media)
                if (delivered) onPasted()
                if (delivered && !privateClip && timestamp!=observedMedia && timestamp>app.clipboard.clearedThrough &&
                    historyEpoch==mediaHistoryEpoch && settings.clipboardHistory && clipboardEligible()) {
                    observedMedia=timestamp
                    rememberMedia(MediaHistoryEntry(media,null,timestamp))
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (current()) clipboardMessage("メディアを読み取れないか、容量上限（1件32 MiB）を超えています。アプリから添付してください") }
            finally { if (!delivered) staged?.let(app.clipboardMedia::discard) }
        }
    }

    private fun canPreviewScreenshot() = settings.recentScreenshots && windowShown && isInputViewShown &&
        visibility.mode!=DisplayMode.HIDDEN && clipboardEligible() && RecentScreenshot.hasAccess(this)

    private fun stopScreenshot() {
        screenshotJob?.cancel()
        screenshotJob=null
        if (screenshotObserverRegistered) {
            contentResolver.unregisterContentObserver(screenshotObserver)
            screenshotObserverRegistered=false
        }
        clearScreenshot()
    }

    private fun clearScreenshot() {
        displayedScreenshot=null
        ui?.showClipboardPreview(null,null,screenshot=true)
    }

    private fun refreshScreenshot() {
        if (!canPreviewScreenshot()) {
            stopScreenshot()
            return
        }
        if (!screenshotObserverRegistered) {
            screenshotObserverRegistered=runCatching {
                contentResolver.registerContentObserver(Uri.parse("content://media"),true,screenshotObserver)
            }.isSuccess
        }
        screenshotJob?.cancel()
        val editorSession=session
        screenshotJob=scope.launch {
            delay(150)
            val found=withContext(Dispatchers.IO) { runCatching { RecentScreenshot.find(this@DualKeyService) }.getOrDefault(emptyList()) }
            if (session!=editorSession || !canPreviewScreenshot()) return@launch
            app.clipboard.rememberScreenshots(found)
            val recent=found.firstOrNull()
            if (recent==null || recent==dismissedScreenshot) {
                clearScreenshot()
                return@launch
            }
            if (recent!=displayedScreenshot) {
                val bitmap=app.clipboardMedia.clipboardThumbnail(recent.uri,recent.mime)
                if (session!=editorSession || !canPreviewScreenshot() || System.currentTimeMillis()>=recent.expiresAt) {
                    clearScreenshot()
                    return@launch
                }
                displayedScreenshot=recent
                ui?.showClipboardPreview(bitmap,"スクリーンショットを挿入",{
                    if (displayedScreenshot==recent && session==editorSession && canPreviewScreenshot() &&
                        System.currentTimeMillis()<recent.expiresAt) {
                        pasteScreenshot(recent)
                    }
                },{
                    dismissedScreenshot=recent
                    clearScreenshot()
                },screenshot=true)
            }
            delay((recent.expiresAt-System.currentTimeMillis()).coerceAtLeast(0))
            if (displayedScreenshot==recent) clearScreenshot()
        }
    }

    private fun pasteScreenshot(recent: RecentScreenshot) {
        if (!canPreviewScreenshot()) return
        val clip=ClipData("スクリーンショット",arrayOf(recent.mime),ClipData.Item(recent.uri))
        pasteClipboardMedia(clip,screenshot=true) {
            dismissedScreenshot=recent
            if (displayedScreenshot==recent) clearScreenshot()
        }
    }

    private fun sendMedia(media: SharedMedia): Boolean {
        if (!hasEditor() || sensitive || numeric || getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked ||
            !ClipboardMedia.accepts(media.mime,currentInputEditorInfo?.contentMimeTypes)) {
            clipboardMessage("この入力欄はこの形式を受け取れません。アプリから添付してください"); return false
        }
        if (System.currentTimeMillis()>=media.expires || !media.file.isFile) {
            clipboardMessage("メディアの有効期限が切れました。コピーし直してください"); return false
        }
        val connection=currentInputConnection ?: return false
        invalidateTranslation()
        commitComposition(false); finishEnglish(); clearState()
        connection.finishComposingText()
        val ok=runCatching { connection.commitContent(
            InputContentInfo(media.uri,ClipDescription("DualKey",arrayOf(media.mime)),null),
            InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,null
        ) }.getOrDefault(false)
        if (!ok) clipboardMessage("アプリがメディアを受け取れませんでした。アプリから添付してください")
        return ok
    }

    private fun currentMedia(): List<MediaHistoryEntry> = if (!settings.clipboardHistory) emptyList()
        else mediaHistory.filter { System.currentTimeMillis()<it.media.expires && it.media.file.isFile }.take(settings.clipboardLimit)
    private fun clearMediaHistory() {
        mediaHistoryEpoch++
        mediaHistory.forEach { app.clipboardMedia.discard(it.media) }
        mediaHistory=emptyList()
        app.clipboardMedia.saveHistory(emptyList())
    }
    private fun toggleMediaPin(entry: MediaHistoryEntry) {
        if (!clipboardEligible() || !settings.clipboardHistory) return
        scope.launch {
            try {
                if (entry.pinned) {
                    if (currentMedia().none { it.copiedAt==entry.copiedAt }) {
                        val media=app.clipboardMedia.stage(entry.media.uri,entry.media.mime,settings.clipboardMediaMinutes)
                        if (settings.clipboardHistory && app.clipboardMedia.pinnedEntries.value.contains(entry))
                            rememberMedia(MediaHistoryEntry(media,entry.preview,entry.copiedAt))
                        else { app.clipboardMedia.discard(media); return@launch }
                    }
                    app.clipboardMedia.unpin(entry)
                } else {
                    app.clipboardMedia.pin(entry)
                    if (!settings.clipboardHistory) app.clipboardMedia.clearPinned()
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { clipboardMessage("固定できませんでした。画像の保存容量または有効期限をご確認ください") }
        }
    }

    private fun clipboardHistory(startOnRecent: Boolean=false) {
        if (!clipboardEligible()) {
            if (clipboardShowing) ui?.hideTranslation()
            clipboardShowing=false
            Toast.makeText(this,"この入力欄ではクリップボード履歴を表示しません",Toast.LENGTH_SHORT).show(); return
        }
        clipboardShowing=true
        val screenshots=if (settings.clipboardHistory && canPreviewScreenshot())
            app.clipboard.screenshotState.value.take(settings.clipboardLimit) else emptyList()
        val pinned=if (settings.clipboardHistory) app.clipboardMedia.pinnedEntries.value else emptyList()
        val media=pinned+currentMedia().filterNot { item -> pinned.any { it.copiedAt==item.copiedAt } }
        ui?.showClipboard(app.clipboard.current(),settings.clipboardHistory,
            { entry -> if (entry in app.clipboard.current()) pasteText(entry.text) },
            { entry -> app.clipboard.remove(entry) },
            { dismissedScreenshot=displayedScreenshot ?: dismissedScreenshot; clearScreenshot(); app.clipboard.clearUnpinned() },
            { clipboardShowing=false; ui?.hideTranslation() },
            media, settings.clipboardLimit,
            { entry -> if (entry in app.clipboardMedia.pinnedEntries.value || currentMedia().any { it.media==entry.media }) sendMedia(entry.media) },
            { entry ->
                if (entry.pinned) app.clipboardMedia.unpin(entry)
                val removed=mediaHistory.filter { it.copiedAt==entry.copiedAt }
                mediaHistory=mediaHistory-removed.toSet()
                app.clipboardMedia.saveHistory(mediaHistory)
                removed.forEach { app.clipboardMedia.discard(it.media) }
                clipboardHistory()
            },
            screenshots,::pasteScreenshot,
            { entry ->
                if (entry==displayedScreenshot) { dismissedScreenshot=entry; clearScreenshot() }
                app.clipboard.removeScreenshot(entry)
            },
            { entry,view ->
                scope.launch {
                    val bitmap=app.clipboardMedia.clipboardThumbnail(entry.uri,entry.mime)
                    if (view.tag==entry && canPreviewScreenshot()) view.setImageBitmap(bitmap)
                }
            },
            { enabled -> scope.launch { app.settings.set(Prefs.clipboardHistory,enabled) } },
            app.clipboard::togglePin,::toggleMediaPin,
            { entry,view ->
                scope.launch {
                    val bitmap=app.clipboardMedia.thumbnail(entry.media)
                    if (view.tag==entry && clipboardEligible()) view.setImageBitmap(bitmap)
                }
            },
            startOnRecent=startOnRecent)
    }
    private fun moveCursor(step: Int) {
        invalidateTranslation()
        if (continuationCandidates && selected in candidates.indices) {
            selected=(selected+step+candidates.size)%candidates.size; showCandidates(); return
        }
        if (converting && candidates.isNotEmpty()) {
            selected=(selected+step+candidates.size)%candidates.size; syncComposition()
        } else {
            commitComposition(); committedTail=null; finishEnglish()
            sendDownUpKeyEvents(if (step<0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT)
        }
    }

    private fun insertSymbol(symbol: String, keepCatalog: Boolean=false) {
        val connection=currentInputConnection ?: return
        invalidateTranslation(keepSymbols=keepCatalog)
        connection.beginBatchEdit()
        try {
            if (!composer.isEmpty) commitComposition()
            if (englishWord.isNotEmpty()) finishEnglish()
            committedTail=null
            connection.commitText(symbol,1)
        } finally {
            connection.endBatchEdit()
        }
        refreshCandidates()
    }

    private fun onScreenKey(key: String) {
        if (!hasEditor() && key !in setOf("full","compact","hide","settings")) return
        if (key=="more_candidates") { moreCandidates(); return }
        if (key!="shift") lastShift=0
        hardwareCandidates=false; hardwarePanel.dismiss()
        when (key) {
            "range_shorter" -> resizeConversion(-1)
            "range_longer" -> resizeConversion(1)
            "expand_candidates" -> moreCandidates(true)
            "paste" -> pasteClipboard()
            "clipboard_history" -> { app.clipboard.prune(); captureClipboard(); refreshClipboardPreview(); refreshScreenshot(); clipboardHistory(startOnRecent=true) }
            "symbol_catalog" -> {
                invalidateTranslation(keepSymbols=true)
                val editorSession=session
                ui?.toggleSymbolCatalog { symbol ->
                    if (session==editorSession && hasEditor()) insertSymbol(symbol,keepCatalog=true)
                }
            }
            "cycle_script" -> cycleScript()
            "mode" -> switchMode()
            "full" -> chooseDisplay(DisplayMode.FULL)
            "compact" -> chooseDisplay(DisplayMode.COMPACT)
            "hide" -> chooseDisplay(DisplayMode.HIDDEN)
            "settings" -> startActivity(Intent(this, MainActivity::class.java).putExtra("settings",true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            "translate" -> translationMenu()
            "symbols" -> {
                symbolPage=if (symbolPage==null) SymbolPage.NUMBERS else null
                rebuild()
            }
            "symbol_page" -> {
                symbolPage=when (symbolPage) {
                    SymbolPage.NUMBERS -> SymbolPage.EXTRA
                    SymbolPage.EXTRA -> SymbolPage.NUMBERS
                    null -> return
                }
                rebuild()
            }
            "space" -> if (symbolPage==null) space() else insertSymbol(" ")
            "enter" -> enter()
            "delete" -> delete()
            "delete_chunk" -> deleteChunk()
            "delete_all" -> deleteBeforeCursor()
            "cursor_left" -> moveCursor(-1)
            "cursor_right" -> moveCursor(1)
            "modify" -> modifyKana()
            "punctuation" -> type(if (composer.text.endsWith("、")) "。" else "、")
            "shift" -> {
                val now=SystemClock.uptimeMillis()
                shift=ScreenShift.tap(shift,if (lastShift>0) now-lastShift else Long.MAX_VALUE,ViewConfiguration.getDoubleTapTimeout().toLong())
                lastShift=now; rebuild()
            }
            else -> {
                // Exclamation and question marks still follow the language around the cursor.
                if (symbolPage!=null && key!="!" && key!="?") {
                    insertSymbol(key)
                    return
                }
                type(key)
                val next=ScreenShift.afterInput(shift,key)
                if (next!=shift) { shift=next; lastShift=0; rebuild() }
            }
        }
    }
    private fun stepHardwareCandidate(step: Int) {
        hardwareCandidates=true
        selected=if (selected<0) (if (step>0) 0 else candidates.lastIndex)
            else (selected+step+candidates.size)%candidates.size
        if (converting) syncComposition() else showCandidates()
    }

    // Freeze the editor's existing composing characters exactly as displayed (including a
    // pending "n"). Do not flush Romaji, accept a candidate, or learn the literal letter.
    // finishComposingText doesn't move the cursor or replace a selection in the editor.
    private fun insertHardwareLatin(letter: Char) {
        val connection=currentInputConnection ?: return
        connection.beginBatchEdit()
        try {
            connection.finishComposingText()
            clearState()
            connection.commitText(letter.toString(),1)
        } finally { connection.endBatchEdit() }
    }
    private fun trackHardwareShift(keyCode: Int,event: KeyEvent,pressed: Boolean) {
        if (event.isFromSource(InputDevice.SOURCE_KEYBOARD) &&
            (keyCode==KeyEvent.KEYCODE_SHIFT_LEFT || keyCode==KeyEvent.KEYCODE_SHIFT_RIGHT))
            physicalShiftLetters.setDown(event.deviceId,keyCode==KeyEvent.KEYCODE_SHIFT_LEFT,pressed)
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!hasEditor()) return super.onKeyDown(keyCode,event)
        trackHardwareShift(keyCode,event,true)
        if (event.repeatCount==0 && !KeyEvent.isModifierKey(keyCode)) restoreShowNotificationOnEditing()
        var handled=true
        when {
            settings.shortcut && settings.displayShortcut.matches(HardwareShortcuts.key(keyCode),HardwareShortcuts.modifiers(event)) -> {
                if (event.repeatCount==0) chooseDisplay(if (visibility.mode==DisplayMode.FULL) DisplayMode.HIDDEN else DisplayMode.FULL)
            }
            settings.ctrlSpace && keyCode==KeyEvent.KEYCODE_SPACE && event.isCtrlPressed && !event.isAltPressed -> { if (event.repeatCount==0) switchMode() }
            keyCode in setOf(KeyEvent.KEYCODE_ZENKAKU_HANKAKU,KeyEvent.KEYCODE_LANGUAGE_SWITCH) -> { if (event.repeatCount==0) switchMode() }
            settings.jisKeyboard && keyCode==KeyEvent.KEYCODE_GRAVE && !event.isShiftPressed && !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed -> {
                // Some JIS hardware reports the key above Tab as GRAVE instead of ZENKAKU_HANKAKU.
                if (event.repeatCount==0) switchMode()
            }
            keyCode==KeyEvent.KEYCODE_EISU -> switchMode(true)
            keyCode==KeyEvent.KEYCODE_KANA || keyCode==KeyEvent.KEYCODE_KATAKANA_HIRAGANA -> switchMode(false)
            keyCode==KeyEvent.KEYCODE_HENKAN && !english -> {
                if (!composer.isEmpty) { hardwareCandidates=true; space() }
                else requestHardwareReconversion()
            }
            keyCode==KeyEvent.KEYCODE_MUHENKAN && !english && !composer.isEmpty -> {
                hardwareCandidates=false
                invalidateTranslation(); resetVariant(); resetConversion(); syncComposition()
            }
            event.isCtrlPressed || event.isAltPressed || event.isMetaPressed -> { commitComposition(); committedTail=null; finishEnglish(); handled=false }
            keyCode==KeyEvent.KEYCODE_SPACE -> {
                if (!composer.isEmpty) hardwareCandidates=!english
                space(physical=true)
            }
            keyCode==KeyEvent.KEYCODE_F6 && hardwareCandidates && converting && candidateLists.all.isNotEmpty() -> {
                if (event.repeatCount==0) {
                    val modes=CandidateMode.entries
                    val step=if (event.isShiftPressed) -1 else 1
                    chooseHardwareMode(modes[(hardwareMode.ordinal+step+modes.size)%modes.size])
                }
            }
            keyCode==KeyEvent.KEYCODE_TAB && !english && !sensitive && candidates.isNotEmpty() &&
                (converting || continuationCandidates || hardwarePredictionOpen) -> {
                stepHardwareCandidate(if (event.isShiftPressed) -1 else 1)
            }
            keyCode==KeyEvent.KEYCODE_TAB && !event.isShiftPressed && hardwareComposition && !composer.isEmpty &&
                !english && !converting && variant==null && japaneseConversionAllowed &&
                predictionsAllowed && settings.japanesePrediction -> {
                // The first Tab opens suggestions without changing the composing text.
                // Tab with no composition remains ordinary form navigation.
                hardwareCandidates=true
                refreshCandidates()
            }
            keyCode==KeyEvent.KEYCODE_ENTER || keyCode==KeyEvent.KEYCODE_NUMPAD_ENTER -> enter(true,event.isShiftPressed)
            keyCode==KeyEvent.KEYCODE_DEL -> {
                if (useNotesBackspace()) {
                    invalidateTranslation()
                    committedTail=null
                    refreshCandidates()
                    handled=false
                } else delete()
            }
            keyCode==KeyEvent.KEYCODE_ESCAPE && (reconversion!=null || reconversionJob?.isActive==true) -> cancelReconversion()
            keyCode==KeyEvent.KEYCODE_ESCAPE && (continuationCandidates || !composer.isEmpty || englishWord.isNotEmpty()) -> {
                invalidateTranslation()
                val closePrediction=hardwarePredictionOpen
                hardwareCandidates=false
                if (composer.isEmpty && englishWord.isEmpty()) { committedTail=null; resetConversion(); refreshCandidates() }
                else if (variant!=null) { resetVariant(); resetConversion(); syncComposition() }
                else if (converting) {
                    hardwareCandidates=conversionSession?.let { it.hasAcceptedParts || it.selectedPrefix!=null }==true
                    cancelConversionStep()
                }
                else if (closePrediction) { resetConversion(); syncComposition() }
                else { composer.clear(); englishWord=""; currentInputConnection?.setComposingText("",1); currentInputConnection?.finishComposingText(); refreshCandidates() }
            }
            converting && event.isShiftPressed && !sensitive && japaneseConversionAllowed &&
                keyCode in setOf(KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_DPAD_RIGHT) -> {
                hardwareCandidates=true
                resizeConversion(if (keyCode==KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)
            }
            keyCode in setOf(KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_DPAD_RIGHT,KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_DPAD_DOWN) -> {
                val vertical=keyCode==KeyEvent.KEYCODE_DPAD_UP || keyCode==KeyEvent.KEYCODE_DPAD_DOWN
                val chooseContinuation=continuationCandidates && (visibility.mode!=DisplayMode.HIDDEN || hardwareCandidates) &&
                    (selected>=0 || vertical)
                val chooseReconversion=hardwareCandidates && reconversion!=null && vertical && !event.isShiftPressed
                if (candidates.isNotEmpty() && (converting || chooseContinuation || hardwarePredictionOpen && vertical || chooseReconversion)) {
                    stepHardwareCandidate(if (keyCode==KeyEvent.KEYCODE_DPAD_LEFT || keyCode==KeyEvent.KEYCODE_DPAD_UP) -1 else 1)
                } else if (chooseReconversion || hardwarePredictionOpen && vertical && candidateLoading) {
                    // A quick Down while suggestions are being computed should not commit the kana.
                    handled=true
                } else { commitComposition(); committedTail=null; finishEnglish(); refreshCandidates(); handled=false }
            }
            else -> {
                val unicode=event.unicodeChar
                if (unicode != 0 && unicode and KeyCharacterMap.COMBINING_ACCENT == 0 && !Character.isISOControl(unicode)) {
                    val physical=event.device?.let { !it.isVirtual && it.keyboardType==InputDevice.KEYBOARD_TYPE_ALPHABETIC }==true
                    val literal=if (!english && !sensitive && !numeric && !event.isFunctionPressed && !event.isSymPressed &&
                        event.isFromSource(InputDevice.SOURCE_KEYBOARD) && keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z)
                        physicalShiftLetters.literal(event.deviceId,unicode,event.isShiftPressed,
                            event.metaState and KeyEvent.META_SHIFT_LEFT_ON!=0,
                            event.metaState and KeyEvent.META_SHIFT_RIGHT_ON!=0) else null
                    if (literal!=null) insertHardwareLatin(literal)
                    else type(String(Character.toChars(unicode)),physical || visibility.mode==DisplayMode.HIDDEN)
                } else handled=false
            }
        }
        if (handled) { consumed += keyCode; return true }
        return super.onKeyDown(keyCode,event)
    }
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        trackHardwareShift(keyCode,event,false)
        return if (consumed.remove(keyCode)) true else super.onKeyUp(keyCode,event)
    }
    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int, candidatesStart: Int, candidatesEnd: Int) {
        super.onUpdateSelection(oldSelStart,oldSelEnd,newSelStart,newSelEnd,candidatesStart,candidatesEnd)
        val selection=editorSelection(newSelStart,newSelEnd)
        val selectionChanged=editorSelection!=selection
        editorSelection=selection
        if (selectionChanged) cancelReconversion()
        val moved=oldSelStart!=newSelStart || oldSelEnd!=newSelEnd
        if (moved) {
            selectionEpoch++
            // Some editors move the cursor without asking Android to show the IME again.
            restoreShowNotificationOnEditing()
        }
        val ownsComposition=!composer.isEmpty || englishWord.isNotEmpty()
        if (ownsComposition && compositionRestoreJob?.isActive==true && candidatesEnd<0 &&
            newSelStart==newSelEnd && newSelEnd==rotationComposition?.end) return
        // Delayed composing-end notifications are normal; cancel only when the cursor leaves
        // that span, or an explicitly selected source changes.
        if (ownsComposition && ((candidatesEnd>=0 && (newSelStart!=candidatesEnd || newSelEnd!=candidatesEnd)) || (candidatesEnd<0 && moved))) {
            // Editor clear/replace notifications can arrive after the next key has
            // already begun a new composing span. Do not commit that new romaji as
            // a literal because of an obsolete cursor report.
            if (selectionReportIsStale(newSelStart,newSelEnd)) return
            lifecycleState("cursor-reset")
            currentInputConnection?.finishComposingText(); clearState()
        } else if (!ownsComposition && moved) {
            if (translationJob!=null) invalidateTranslation()
            committedTail?.let { if (!validTail(it)) { committedTail=null; resetConversion(); refreshCandidates() } }
        }
        if (selectionChanged) scheduleReconversion()
    }
    private fun editorSelection(start: Int,end: Int): EditorSelection? =
        if (start>=0 && end>=0 && start!=end) EditorSelection(start,end) else null

    private fun requestHardwareReconversion(): Boolean {
        if (english || !selectionConversionAllowed) return false
        val connection=currentInputConnection ?: return false
        val source=runCatching { connection.getSelectedText(0)?.toString() }.getOrNull()
        // A Space arriving before updateSelection must still protect the highlighted text.
        if (source.isNullOrEmpty() && editorSelection==null) return false
        val bounds=selectionBounds(connection)
        val range=if (bounds!=null) editorSelection(bounds.first,bounds.second) else editorSelection
        if (source.isNullOrEmpty()) return range!=null
        if (range==null || range.length!=source.length) return true
        val request=Reconversion(range,source,session)
        if (reconversion==request) {
            if (candidates.isNotEmpty()) stepHardwareCandidate(1)
        } else {
            editorSelection=range
            scheduleReconversion(request)
        }
        return true
    }

    private fun scheduleReconversion(explicit: Reconversion?=null) {
        val physical=explicit!=null
        if (!canReconvert(physical) || !physical && (reconversion!=null || reconversionJob?.isActive==true)) return
        val range=editorSelection ?: return
        if (physical) invalidateTranslation()
        if (range.length>DictionaryConversionEngine.MAX_RECONVERSION_LENGTH) return
        val engine=conversion as? DictionaryConversionEngine ?: return
        val editorSession=session
        if (explicit!=null) {
            prepareReconversion(explicit)
            hardwareCandidates=true
            hardwareMode=CandidateMode.ALL
            candidateLoading=true
            setCandidateRecords(CandidateLists())
            showCandidates()
        }
        reconversionJob=scope.launch {
            try {
                // Dragging a selection handle can report many intermediate ranges.
                if (!physical) delay(120)
                if (!canReconvert(physical) || session!=editorSession || editorSelection!=range) return@launch
                val connection=currentInputConnection ?: return@launch
                val source=explicit?.text ?: runCatching { connection.getSelectedText(0)?.toString() }.getOrNull()
                if (source.isNullOrBlank() || source.length!=range.length || selectionReportIsStale(range.start,range.end)) return@launch
                val choices=if (settings.learningEnabled && learningAllowed) app.learning.state.value.entries else emptyList()
                val alternatives=withContext(Dispatchers.Default) {
                    engine.reconvert(source) { reading ->
                        ensureActive()
                        JapaneseCandidates.generate(reading,false,48,engine,choices).all
                    }
                }
                if (alternatives.isEmpty() || !canReconvert(physical) || session!=editorSession || editorSelection!=range) return@launch
                prepareReconversion(explicit ?: Reconversion(range,source,editorSession))
                candidateLoading=false
                setCandidateRecords(CandidateLists(alternatives,alternatives))
                if (physical) selected=0
                showCandidates()
            } finally {
                if (explicit!=null && reconversion===explicit && candidateLoading) cancelReconversion()
            }
        }
    }

    private fun prepareReconversion(request: Reconversion) {
        candidateJob?.cancel()
        candidateQuery=null
        committedTail=null
        continuationCandidates=false
        reconversion=request
        selected=-1
    }

    private fun cancelReconversion() {
        reconversionJob?.cancel()
        reconversionJob=null
        if (reconversion==null) return
        reconversion=null
        hardwareCandidates=false
        candidateLoading=false
        selected=-1
        setCandidateRecords(CandidateLists())
        showCandidates()
    }

    private fun commitReconversion(request: Reconversion,text: String) {
        val connection=currentInputConnection ?: return
        if (!canReconvert(hardwareCandidates) || request.session!=session || request.selection!=editorSelection) {
            cancelReconversion()
            return
        }
        val replaced=runCatching {
            connection.beginBatchEdit()
            try {
                val range=request.selection
                if (selectionReportIsStale(range.start,range.end) ||
                    connection.getSelectedText(0)?.toString()!=request.text) false
                else connection.finishComposingText() && connection.commitText(text,1)
            } finally { connection.endBatchEdit() }
        }.getOrDefault(false)
        if (replaced) editorSelection=null
        cancelReconversion()
    }

    private fun selectionReportIsStale(start: Int,end: Int): Boolean =
        currentInputConnection?.let(::selectionBounds)?.let { it.first!=start || it.second!=end } ?: false

    private fun selectionBounds(connection: InputConnection): Pair<Int,Int>? = runCatching {
        if (Build.VERSION.SDK_INT>=31) {
            val position=connection.getSurroundingText(0,0,0)
            if (position!=null && position.offset>=0) return@runCatching (
                (position.offset+position.selectionStart) to (position.offset+position.selectionEnd))
        }
        val extracted=connection.getExtractedText(ExtractedTextRequest().apply { hintMaxChars=1; hintMaxLines=1 },0)
            ?: return@runCatching null
        if (extracted.selectionStart<0 || extracted.selectionEnd<0) null
        else (extracted.startOffset+extracted.selectionStart) to (extracted.startOffset+extracted.selectionEnd)
    }.getOrNull()
    private fun translationMenu() {
        if (sensitive || numeric) return
        invalidateTranslation()
        val directions=listOf<Pair<String,()->Unit>>("Googleで日→英" to { startTranslation(true) }, "Googleで英→日" to { startTranslation(false) })
        ui?.showTranslation("Googleで翻訳する方向を選んでください。未確定の文章、または選択中の文章が対象です。",
            (if (settings.toEnglish) directions else directions.reversed()) + ("閉じる" to { invalidateTranslation() }))
    }
    private fun startTranslation(toEnglish: Boolean, allowDownload: Boolean = false) {
        if (sensitive || numeric) return
        val ic=currentInputConnection ?: return
        val own=if (english) englishWord else variant?.text ?: composer.reading
        val fromSelection=own.isEmpty()
        val source=if (fromSelection) ic.getSelectedText(0)?.toString().orEmpty() else own
        if (source.isBlank() || source.length>5000) { ui?.showTranslation("未確定の文章か選択範囲を用意してください（最大5,000文字）。",listOf("閉じる" to { invalidateTranslation() })); return }
        translationJob?.cancel()
        val sessionId=session; val sourceRevision=revision
        translationJob=scope.launch {
            try {
                if (!translator.ready()) {
                    if (!allowDownload) {
                        ui?.showTranslation("翻訳には日本語モデル（約30MB）の取得が必要です。Wi-Fi接続でダウンロードします。文章は端末内で処理します。",listOf("取得して翻訳" to { startTranslation(toEnglish,true) }, "キャンセル" to { invalidateTranslation() }))
                        return@launch
                    }
                    ui?.showTranslation("翻訳モデルを取得しています…",listOf("閉じる" to { invalidateTranslation() }))
                    translator.download(toEnglish)
                }
                val result=translator.translate(source,toEnglish)
                if (session!=sessionId || revision!=sourceRevision || sensitive) return@launch
                ui?.showTranslation("Google翻訳（端末内）\n$result\n翻訳には誤りが含まれる場合があります。",listOf("この訳を入力" to {
                    if (session==sessionId && revision==sourceRevision && !sensitive && (!fromSelection || currentInputConnection?.getSelectedText(0)?.toString()==source)) {
                        compositionRestoreJob?.cancel(); compositionRestoreJob=null; currentInputConnection?.commitText(result,1); rotationComposition=null; composingEnd=null; resetVariant(); composer.clear(); englishWord=""; resetConversion(); refreshCandidates(); invalidateTranslation()
                    } else { invalidateTranslation(); Toast.makeText(this@DualKeyService,"入力先が変わりました。翻訳し直してください。",Toast.LENGTH_SHORT).show() }
                }, "キャンセル" to { invalidateTranslation() }), attribution=true)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (session==sessionId) ui?.showTranslation("翻訳できませんでした。モデル取得時のWi-Fi接続を確認してください。通常の入力は続けられます。",listOf("閉じる" to { invalidateTranslation() })) }
        }
    }
    private fun cycleScript() {
        if (sensitive || numeric || !japaneseConversionAllowed || english) {
            Toast.makeText(this,"日本語の文字入力欄で表記を切り替えられます。",Toast.LENGTH_SHORT).show()
            return
        }
        if (composer.isEmpty) {
            Toast.makeText(this,"入力中の文字を切り替えます。文字を入力し、確定前に押してください。",Toast.LENGTH_LONG).show()
            return
        }
        invalidateTranslation()
        val reading=composer.reading
        if (reading.length>5000) { Toast.makeText(this,"表記切り替えは5,000文字までです。",Toast.LENGTH_SHORT).show(); return }
        val japanese=if (converting) displayedComposition()
            else conversion.candidates(reading,false,2).firstOrNull()?.text ?: reading
        val request=variant?.takeIf { it.reading==reading }?.next() ?: CompositionVariant.start(reading,japanese)
        verifiedEnglishVariant=null; variant=request; resetConversion(); syncComposition()
        if (request.script!=CompositionScript.ENGLISH) return
        val inputSession=session; val inputRevision=revision
        fun current() = variant===request && session==inputSession && revision==inputRevision && inputStarted && !sensitive
        variantJob=scope.launch {
            try {
                val lexicon=app.semanticDictionary.lexicon.value ?: withTimeoutOrNull(3000) { app.semanticDictionary.lexicon.first { it!=null } }
                val (word,verified)=withContext(Dispatchers.Default) {
                    val value=SemanticConversion.english(lexicon,request.reading,request.japanese)
                    value to (value!=null && SemanticConversion.isAttestedLatinSpelling(request.reading,value,request.japanese,lexicon,conversion))
                }
                if (!current()) return@launch
                if (word==null && !translator.ready()) {
                    if (current()) Toast.makeText(this@DualKeyService,"この文章の英語変換には「設定 → 翻訳」のモデル取得が必要です。もう一度押すとひらがなへ戻ります。",Toast.LENGTH_LONG).show()
                    return@launch
                }
                val translated=word ?: withTimeout(15_000) { translator.translate(request.japanese,true) }
                if (current() && translated.isNotBlank() && translated.length<=5000) {
                    variant=request.copy(text=translated,googlePowered=word==null)
                    verifiedEnglishVariant=if (verified) variant else null
                    syncComposition()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (current()) Toast.makeText(this@DualKeyService,"英語へ切り替えられませんでした。もう一度押すとひらがなへ戻ります。",Toast.LENGTH_SHORT).show()
            }
        }
    }
}
