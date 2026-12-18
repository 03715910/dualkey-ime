package io.github.user03715910.dualkey.settings

import android.app.KeyguardManager
import android.content.Intent
import android.os.Bundle
import android.os.UserManager
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import io.github.dualkey.core.SharedHistoryPolicy
import io.github.user03715910.dualkey.DualKeyApp
import io.github.user03715910.dualkey.R
import kotlinx.coroutines.launch

/** Only handles the specifically shared plain text. Never reads the system clipboard. */
class SaveSharedTextActivity : AppCompatActivity() {
    private lateinit var app: DualKeyApp
    private fun unlocked(): Boolean =
        getSystemService(UserManager::class.java).isUserUnlocked &&
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun enabled()=app.settings.state.value.let { it.preferencesReadable && it.clipboardHistory }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        app=application as DualKeyApp
        if (!unlocked()) { finish(); return }
        val text=runCatching { sharedText(intent) }.getOrNull()
        if (text==null) { end(false); return }
        lifecycleScope.launch {
            app.settings.awaitLoaded()
            if (!SharedHistoryPolicy.accepts(text,enabled(),unlocked(),false)) { end(false); return@launch }
            // An exported share target can be launched by any app. Merely launching it must never save.
            val dialog=AlertDialog.Builder(this@SaveSharedTextActivity)
                .setTitle(R.string.share_history_label)
                .setMessage(getString(R.string.share_history_question,text.take(160)))
                .setNegativeButton(android.R.string.cancel) { _,_ -> finish() }
                .setPositiveButton(R.string.share_history_confirm) { _,_ ->
                    lifecycleScope.launch {
                        val ok=SharedHistoryPolicy.accepts(text,enabled(),unlocked(),false) &&
                            app.clipboard.add(text,false) { unlocked() }?.await()==true
                        end(ok)
                    }
                }
                .setOnCancelListener { finish() }.create()
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            dialog.show()
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured=true
        }
    }

    private fun end(saved: Boolean) {
        Toast.makeText(this,if (saved) R.string.share_history_saved else R.string.share_history_not_saved,Toast.LENGTH_SHORT).show()
        finish()
    }
}

internal fun sharedText(intent: Intent): String? {
        if (intent.action!=Intent.ACTION_SEND || intent.type!="text/plain" || intent.data!=null || intent.selector!=null ||
            intent.hasExtra(Intent.EXTRA_STREAM) || intent.hasExtra(Intent.EXTRA_INTENT)) return null
        val clip=intent.clipData
        if (intent.getBooleanExtra("android.content.extra.IS_SENSITIVE",false) ||
            clip?.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE",false)==true) return null
        if (clip!=null && clip.itemCount!=1) return null
        val item=clip?.getItemAt(0)
        if (item?.uri!=null || item?.intent!=null) return null
        val extra=intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
        val fromClip=item?.text
        if ((extra?.length ?: 0)>2000 || (fromClip?.length ?: 0)>2000) return null
        if (extra!=null && fromClip!=null && extra.toString()!=fromClip.toString()) return null
        return (extra ?: fromClip)?.toString()
    }
