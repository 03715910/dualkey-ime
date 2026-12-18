package io.github.user03715910.dualkey.ime

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.dualkey.core.DisplayMode
import io.github.user03715910.dualkey.*
import kotlinx.coroutines.*

/** Local control notification. Contains no editor names, entered text, or network operations. */
object KeyboardVisibilityNotification {
    const val CHANNEL="keyboard_visibility"
    const val ID=30
    const val HIDE="io.github.user03715910.dualkey.HIDE_KEYBOARD"
    const val SHOW="io.github.user03715910.dualkey.SHOW_KEYBOARD"
    fun selected(context: Context)=Settings.Secure.getString(context.contentResolver,Settings.Secure.DEFAULT_INPUT_METHOD)
        ?.substringBefore('/')==context.packageName
    fun ensureChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL,"キーボードの表示切り替え",NotificationManager.IMPORTANCE_LOW).apply {
                description="通知から画面キーボードを表示・非表示にします"; setShowBadge(false)
            })
    }
    fun appNotificationsAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT>=33 && ContextCompat.checkSelfPermission(context,Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) return false
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }
    fun permitted(context: Context): Boolean =
        appNotificationsAllowed(context) && context.getSystemService(NotificationManager::class.java)
            .getNotificationChannel(CHANNEL)?.importance!=NotificationManager.IMPORTANCE_NONE

    fun restoreShowActionIfMissing(context: Context) {
        val app=context.applicationContext as DualKeyApp
        if (!app.hardwareKeyboardConnected.value || ImeControl.state.value.keyboardVisible ||
            !app.settings.isLoaded || !app.settings.state.value.visibilityNotification ||
            !permitted(context)) return
        val manager=context.getSystemService(NotificationManager::class.java)
        if (manager.activeNotifications.none { it.id==ID && it.tag==null }) refresh(context)
    }
    fun refresh(context: Context) {
        val app=context.applicationContext as DualKeyApp
        val manager=NotificationManagerCompat.from(context)
        if (!app.settings.isLoaded || !app.settings.state.value.visibilityNotification || !selected(context)) {
            manager.cancel(ID); return
        }
        // Make the notification category available in Android Settings even before permission is granted.
        ensureChannel(context)
        if (!permitted(context)) {
            manager.cancel(ID); return
        }
        // Keep the runtime permission check at the posting site as well as in the UI helper.
        if (Build.VERSION.SDK_INT>=33 && ContextCompat.checkSelfPermission(context,Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) return
        val state=ImeControl.state.value
        val pending=app.settings.state.value.pendingNotificationDisplay
        // Bind each tap to its labelled intent when posting. Pulling down the shade may
        // hide the IME and restart the editor before the receiver runs.
        // On hardware-keyboard devices the shade can temporarily drop the input
        // surface. Base the body action on the selected mode, not this transient.
        val primaryShow = pending?.let { it==DisplayMode.HIDDEN } ?:
            if (app.hardwareKeyboardConnected.value) state.mode==DisplayMode.HIDDEN else !state.keyboardVisible
        fun command(show: Boolean) = PendingIntent.getBroadcast(context,ID,
            Intent(context,KeyboardVisibilityReceiver::class.java).setAction(if (show) SHOW else HIDE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        fun button(show: Boolean) = NotificationCompat.Action.Builder(R.drawable.ic_dualkey,
            if (show) "キーボードを表示" else "キーボードを隠す",command(show))
            .setShowsUserInterface(false).setAuthenticationRequired(true).build()
        val message=when {
            pending==DisplayMode.FULL && !state.editorActive -> "次の入力欄で画面キーボードを表示します"
            pending==DisplayMode.HIDDEN && !state.editorActive -> "次の入力欄で画面キーボードを隠します"
            else -> if (primaryShow) "タップで画面キーボードを表示" else "タップで画面キーボードを隠す"
        }
        val notification=NotificationCompat.Builder(context,CHANNEL).setSmallIcon(R.drawable.ic_dualkey)
            .setContentTitle("DualKey：キーボード表示切替").setContentText(message)
            .setContentIntent(command(primaryShow)).setOngoing(true).setAutoCancel(false).setOnlyAlertOnce(true).setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            // Stable button order, irrespective of SystemUI's transient visibility.
            .addAction(button(true)).addAction(button(false)).build()
        runCatching { manager.notify(ID,notification) }
    }
}

class KeyboardVisibilityReceiver: BroadcastReceiver() {
    override fun onReceive(context: Context,intent: Intent) {
        val target=when(intent.action) {
            KeyboardVisibilityNotification.SHOW -> DisplayMode.FULL
            KeyboardVisibilityNotification.HIDE -> DisplayMode.HIDDEN
            else -> return
        }
        if (context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return
        val result=goAsync()
        val app=context.applicationContext as DualKeyApp
        app.scope.launch {
            try {
                withTimeout(5000) {
                    app.settings.awaitLoaded()
                    if (!KeyboardVisibilityNotification.selected(context)) return@withTimeout
                    if (!app.settings.queueNotificationDisplay(target)) return@withTimeout
                    ImeControl.request(target,notification=true)
                    KeyboardVisibilityNotification.refresh(context)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* A control notification must never stop ordinary input. */ }
            finally { result.finish() }
        }
    }
}
