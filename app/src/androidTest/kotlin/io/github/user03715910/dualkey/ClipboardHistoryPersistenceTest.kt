package io.github.user03715910.dualkey

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.user03715910.dualkey.data.ClipboardEntry
import io.github.user03715910.dualkey.data.ClipboardHistoryStore
import io.github.user03715910.dualkey.data.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class ClipboardHistoryPersistenceTest {
    private val app=InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as DualKeyApp
    private val recent="保存済みのテスト文"
    private val pinned="固定済みのテスト文"
    private val added="新しくコピーしたテスト文"

    private fun row(text: String,time: Long,pinned: Boolean=false) =
        JSONObject().put("text",text).put("time",time).put("pinned",pinned)

    private fun validHistory(now: Long) =
        JSONArray().put(row(pinned,now-25*60*60*1000L,pinned=true)).put(row(recent,now))

    private suspend fun withHistory(test: suspend (Context,File)->Unit) {
        check(Build.MODEL.contains("sdk_gphone") || Build.FINGERPRINT.contains("generic"))
        app.settings.awaitLoaded()
        val originallyEnabled=app.settings.state.value.clipboardHistory
        val directory=Files.createTempDirectory(app.cacheDir.toPath(),"history-test-").toFile()
        val context=object: ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File = directory
            override fun getSharedPreferences(name: String,mode: Int) =
                super.getSharedPreferences("$name-${directory.name}",mode)
        }
        try {
            app.settings.set(Prefs.clipboardHistory,true)
            withTimeout(10_000) { app.settings.state.first { it.clipboardHistory } }
            test(context,File(directory,"clipboard-history.json"))
        } finally {
            directory.listFiles()?.forEach { it.delete() }
            directory.delete()
            app.settings.set(Prefs.clipboardHistory,originallyEnabled)
        }
    }

    private suspend fun withStore(context: Context,test: suspend (ClipboardHistoryStore)->Unit) {
        val job=SupervisorJob()
        val scope=CoroutineScope(job+Dispatchers.IO)
        try {
            test(ClipboardHistoryStore(context,scope,app.settings))
        } finally {
            job.cancelAndJoin()
        }
    }

    private suspend fun ClipboardHistoryStore.awaitHistory(): List<ClipboardEntry> =
        withTimeout(10_000) { state.first { it.isNotEmpty() } }

    private suspend fun ClipboardHistoryStore.record(text: String) {
        withTimeout(10_000) { checkNotNull(add(text,false)).join() }
    }

    @Test fun malformedRowDoesNotDiscardValidHistoryOrPinnedEntries() = runBlocking {
        withHistory { context,file ->
            val now=System.currentTimeMillis()
            val malformed=JSONObject().put("time",now)
            val expired=row("期限切れのテスト文",now-25*60*60*1000L)
            val data=JSONArray().put(row(pinned,now-25*60*60*1000L,pinned=true))
                .put(malformed).put(expired).put(row(recent,now))
            file.writeText(data.toString())

            withStore(context) { store ->
                assertEquals(listOf(pinned,recent),store.awaitHistory().map { it.text })
                assertTrue(store.current().first().pinned)
                assertEquals(2,JSONArray(file.readText()).length())
                store.record(added)
            }
            withStore(context) { store ->
                assertEquals(listOf(pinned,added,recent),store.awaitHistory().map { it.text })
            }
        }
    }

    @Test fun failedWriteKeepsPreviousHistoryInMemoryAndOnDisk() = runBlocking {
        withHistory { context,file ->
            val original=validHistory(System.currentTimeMillis()).toString()
            file.writeText(original)
            withStore(context) { store ->
                assertEquals(listOf(pinned,recent),store.awaitHistory().map { it.text })
                // Force AtomicFile.startWrite to fail without changing the existing history.
                val blockedWrite=File(file.path+".new")
                assertTrue(blockedWrite.mkdir())
                assertEquals(false,store.add(added,false)?.await())
                assertEquals(listOf(pinned,recent),store.current().map { it.text })
                assertEquals(original,file.readText())

                assertTrue(blockedWrite.delete())
                assertEquals(true,store.add(added,false)?.await())
                assertEquals(listOf(pinned,added,recent),store.current().map { it.text })
            }
            withStore(context) { store ->
                assertEquals(listOf(pinned,added,recent),store.awaitHistory().map { it.text })
            }
        }
    }

    @Test fun unavailableHistoryIsPreservedAndRetriedAfterItBecomesReadable() = runBlocking {
        withHistory { context,file ->
            val unreadable="["
            file.writeText(unreadable)
            withStore(context) { store ->
                store.record(added)
                assertTrue(store.current().isEmpty())
                assertEquals(unreadable,file.readText())

                file.writeText(validHistory(System.currentTimeMillis()).toString())
                store.record(added)
                assertEquals(listOf(pinned,added,recent),store.current().map { it.text })
            }
        }
    }

    @Test fun permissionLostAtCommitDoesNotWriteHistory() = runBlocking {
        withHistory { context,file ->
            val original=validHistory(System.currentTimeMillis()).toString()
            file.writeText(original)
            withStore(context) { store ->
                store.awaitHistory()
                var checks=0
                assertEquals(false,store.add(added,false) { ++checks==1 }?.await())
                assertEquals(listOf(pinned,recent),store.current().map { it.text })
                assertEquals(original,file.readText())
            }
        }
    }

    @Test fun bulkDeletionKeepsPinnedTextAfterReopeningStore() = runBlocking {
        withHistory { context,file ->
            file.writeText(validHistory(System.currentTimeMillis()).toString())
            withStore(context) { store ->
                assertEquals(listOf(pinned,recent),store.awaitHistory().map { it.text })
                assertTrue(withTimeout(10_000) { store.clearUnpinned().await() })
                assertEquals(listOf(pinned),store.current().map { it.text })
            }
            withStore(context) { store ->
                assertEquals(listOf(pinned),store.awaitHistory().map { it.text })
                assertTrue(store.current().single().pinned)
            }
        }
    }
}
