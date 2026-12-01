package io.github.user03715910.dualkey

import android.app.Application
import android.content.res.Configuration
import android.hardware.input.InputManager
import android.view.InputDevice
import io.github.user03715910.dualkey.data.SettingsStore
import io.github.user03715910.dualkey.data.LearningStore
import io.github.user03715910.dualkey.conversion.JapaneseDictionary
import io.github.user03715910.dualkey.conversion.SemanticDictionary
import io.github.user03715910.dualkey.update.UpdateScheduler
import io.github.user03715910.dualkey.update.UpdateRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import io.github.dualkey.core.DisplayMode
import io.github.user03715910.dualkey.ime.KeyboardVisibilityNotification
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.util.concurrent.atomic.AtomicLong

class DualKeyApp : Application(), InputManager.InputDeviceListener {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val inputManager by lazy { getSystemService(InputManager::class.java) }
    private val connectedKeyboard = MutableStateFlow(false)
    val hardwareKeyboardConnected = connectedKeyboard.asStateFlow()
    lateinit var settings: SettingsStore; private set
    val updates by lazy { UpdateRepository(this) }
    val clipboardMedia by lazy { io.github.user03715910.dualkey.data.ClipboardMedia(this,scope) }
    lateinit var japaneseDictionary: JapaneseDictionary; private set
    lateinit var semanticDictionary: SemanticDictionary; private set
    lateinit var learning: LearningStore; private set
    lateinit var symbols: io.github.user03715910.dualkey.conversion.SymbolDictionary; private set
    lateinit var expressions: io.github.user03715910.dualkey.conversion.ExpressionDictionary; private set
    lateinit var clipboard: io.github.user03715910.dualkey.data.ClipboardHistoryStore; private set
    override fun onCreate() {
        super.onCreate()
        settings = SettingsStore(this, scope)
        learning = LearningStore(this,scope) { settings.isLoaded && settings.state.value.learningEnabled }
        japaneseDictionary = JapaneseDictionary(this, scope) { settings.state.value.dictionary }
        semanticDictionary = SemanticDictionary(this,scope)
        symbols=io.github.user03715910.dualkey.conversion.SymbolDictionary(this,scope)
        expressions=io.github.user03715910.dualkey.conversion.ExpressionDictionary(this,scope)
        clipboard=io.github.user03715910.dualkey.data.ClipboardHistoryStore(this,scope,settings)
        inputManager.registerInputDeviceListener(this,Handler(Looper.getMainLooper()))
        refreshHardwareKeyboard()
        clipboardMedia // remove expired staging from an earlier process
        scope.launch {
            var lastFullClear=0L
            clipboard.clearEvents.filter { it.generation!=0L }.collect { event ->
                clipboardMedia.saveHistory(emptyList())
                if (event.lastFullClear>lastFullClear) {
                    lastFullClear=event.lastFullClear
                    clipboardMedia.clearPinned()
                }
            }
        }
        scope.launch { settings.awaitLoaded(); settings.state.map { it.autoCheck }.distinctUntilChanged().collect { UpdateScheduler.schedule(this@DualKeyApp, it) } }
        scope.launch {
            settings.awaitLoaded()
            combine(settings.state,ImeControl.state,hardwareKeyboardConnected) { s,v,connected ->
                Triple(s.visibilityNotification,s.pendingNotificationDisplay,v to connected)
            }
                .distinctUntilChanged().collect { (enabled,_,_) ->
                    if (!enabled) ImeControl.requests.value?.takeIf { it.notification }?.let { ImeControl.requests.compareAndSet(it,null) }
                    KeyboardVisibilityNotification.refresh(this@DualKeyApp)
                }
        }
        contentResolver.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD),false,
            object: ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) { KeyboardVisibilityNotification.refresh(this@DualKeyApp) }
            })
    }

    override fun onInputDeviceAdded(deviceId: Int) = refreshHardwareKeyboard()
    override fun onInputDeviceRemoved(deviceId: Int) = refreshHardwareKeyboard()
    override fun onInputDeviceChanged(deviceId: Int) = refreshHardwareKeyboard()
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshHardwareKeyboard()
    }

    private fun refreshHardwareKeyboard() {
        val config=resources.configuration
        connectedKeyboard.value=inputManager.inputDeviceIds.any { id ->
            val device=inputManager.getInputDevice(id) ?: return@any false
            !device.isVirtual && device.keyboardType==InputDevice.KEYBOARD_TYPE_ALPHABETIC &&
                device.supportsSource(InputDevice.SOURCE_KEYBOARD)
        } || (config.keyboard==Configuration.KEYBOARD_QWERTY && config.hardKeyboardHidden==Configuration.HARDKEYBOARDHIDDEN_NO)
    }
}

object ImeControl {
    data class DisplayRequest(val mode: DisplayMode,val notification: Boolean,val id: Long)
    data class UiState(val editorActive: Boolean=false,val keyboardVisible: Boolean=false,val mode: DisplayMode=DisplayMode.HIDDEN)
    private val sequence=AtomicLong()
    val requests = MutableStateFlow<DisplayRequest?>(null)
    val state=MutableStateFlow(UiState())
    @Volatile var inputActive = false
    fun request(mode: DisplayMode,notification: Boolean=false) { requests.value = DisplayRequest(mode,notification,sequence.incrementAndGet()) }
}
