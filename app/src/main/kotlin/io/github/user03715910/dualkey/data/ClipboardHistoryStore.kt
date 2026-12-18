package io.github.user03715910.dualkey.data

import android.content.Context
import android.content.ContentUris
import android.net.Uri
import android.util.Log
import androidx.core.util.AtomicFile
import io.github.dualkey.core.ClipboardPrivacy
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

data class ClipboardEntry(val text: String,val time: Long,val pinned: Boolean=false)

/** Opt-in, private, 24-hour history. Never includes URIs, intents, or marked-sensitive clips. */
class ClipboardHistoryStore(context: Context,private val scope: CoroutineScope,private val settings: SettingsStore) {
    private val screenshotPrefs=context.getSharedPreferences("screenshot-history",Context.MODE_PRIVATE)
    private val screenshotOrder=compareBy<RecentScreenshot>({ it.addedAt },{ ContentUris.parseId(it.uri) })
    private val screenshots=MutableStateFlow(runCatching {
        val json=JSONArray(screenshotPrefs.getString("entries","[]"))
        (0 until minOf(json.length(),100)).map { i ->
            val item=json.getJSONObject(i)
            RecentScreenshot(Uri.parse(item.getString("uri")),item.getString("mime"),item.getLong("time"))
        }
    }.getOrDefault(emptyList()))
    internal val screenshotState=screenshots.asStateFlow()
    private val file=AtomicFile(File(context.noBackupFilesDir,"clipboard-history.json"))
    private val stagedFile=File(file.baseFile.path+".new")
    private val mutex=Mutex()
    private val loaded=CompletableDeferred<Unit>()
    private var historyRead=false
    private var appliedClearEpoch=0L
    private val snapshot=MutableStateFlow<List<ClipboardEntry>>(emptyList())
    val state=snapshot.asStateFlow()
    internal data class ClearEvent(val generation: Long,val lastFullClear: Long)
    private val clears=MutableStateFlow(ClearEvent(0L,0L))
    internal val clearEvents=clears.asStateFlow()
    fun current(): List<ClipboardEntry> =
        if (settings.state.value.clipboardHistory) unexpired(snapshot.value,System.currentTimeMillis()) else emptyList()
    fun prune() { updateHistory { unexpired(it,System.currentTimeMillis()) } }
    @Volatile internal var clearedThrough=0L
        private set
    init {
        scope.launch(Dispatchers.IO) {
            try {
                settings.awaitLoaded()
                mutex.withLock {
                    if (settings.state.value.clipboardHistory) readHistory()
                }
            } finally { loaded.complete(Unit) }
        }
        scope.launch {
            settings.awaitLoaded(); loaded.await()
            settings.state.map { Triple(it.preferencesReadable,it.clipboardHistory,it.clipboardLimit) }
                .distinctUntilChanged().collect { (readable,enabled,_) ->
                    if (!readable) return@collect
                    if (!enabled) clear(includePinned=true)
                    else updateHistory { limitEntries(it,settings.state.value.clipboardLimit) }
                }
        }
    }

    // Guarded by mutex. A failed read leaves the original file available for a later retry.
    private fun readHistory(): Boolean {
        if (historyRead) return true
        val array=try {
            file.openRead().use { input ->
                if (input.channel.size()>2_000_000) return false
                JSONArray(input.bufferedReader().readText())
            }
        } catch (_: FileNotFoundException) {
            if (file.baseFile.exists()) return false
            JSONArray()
        } catch (_: IOException) {
            return false
        } catch (_: JSONException) {
            return false
        }
        val entries=(0 until minOf(array.length(),120)).mapNotNull { index ->
            val item=array.optJSONObject(index) ?: return@mapNotNull null
            val text=item.opt("text") as? String ?: return@mapNotNull null
            val time=item.optLong("time",0L)
            if (time<=0L || !ClipboardPrivacy.retain(text,false)) return@mapNotNull null
            ClipboardEntry(text,time,item.optBoolean("pinned"))
        }
        val restored=unexpired(entries,System.currentTimeMillis()).distinctBy { it.text }
        if (restored.size<array.length()) persistHistory(restored)
        snapshot.value=restored
        historyRead=true
        return true
    }
    // Store only MediaStore references. Thumbnail and paste bytes are read on demand.
    @Synchronized internal fun rememberScreenshots(found: List<RecentScreenshot>) {
        val options=settings.state.value
        if (!options.clipboardHistory || !options.recentScreenshots) return
        val lastTime=screenshotPrefs.getLong("last_time",0)
        val lastId=screenshotPrefs.getLong("last_id",-1)
        val added=found.filter { it.addedAt>lastTime ||
            (it.addedAt==lastTime && ContentUris.parseId(it.uri)>lastId) }
        val latest=added.maxWithOrNull(screenshotOrder) ?: return
        writeScreenshots((added+screenshots.value).distinctBy { it.uri }.sortedWith(screenshotOrder.reversed())
            .take(options.clipboardLimit),latest.addedAt,ContentUris.parseId(latest.uri))
    }

    @Synchronized internal fun removeScreenshot(entry: RecentScreenshot) {
        writeScreenshots(screenshots.value.filterNot { it==entry })
    }

    @Synchronized private fun clearScreenshots() {
        if (screenshots.value.isEmpty()) return
        writeScreenshots(emptyList(),System.currentTimeMillis(),Long.MAX_VALUE)
    }

    private fun writeScreenshots(entries: List<RecentScreenshot>,time: Long?=null,id: Long=0) {
        val json=JSONArray()
        entries.forEach { json.put(JSONObject().put("uri",it.uri.toString()).put("mime",it.mime).put("time",it.addedAt)) }
        screenshotPrefs.edit().putString("entries",json.toString()).apply {
            if (time!=null) putLong("last_time",time).putLong("last_id",id)
        }.apply()
        screenshots.value=entries
    }

    private fun persistHistory(entries: List<ClipboardEntry>): Boolean {
        val array=JSONArray()
        entries.forEach { array.put(JSONObject().put("text",it.text).put("time",it.time).put("pinned",it.pinned)) }
        return try {
            val output=file.startWrite()
            try {
                output.write(array.toString().toByteArray(Charsets.UTF_8))
                // AtomicFile logs sync failures internally. Detect them before replacing the old file.
                output.fd.sync()
                file.finishWrite(output)
            } catch (e: IOException) {
                file.failWrite(output)
                throw e
            }
            // AndroidX leaves the staging file in place if the rename fails.
            if (stagedFile.exists()) throw IOException("Could not commit clipboard history")
            true
        } catch (_: IOException) {
            Log.w("ClipboardHistoryStore","Could not save clipboard history")
            false
        }
    }

    private fun updateHistory(canCommit: () -> Boolean = { true }, change: (List<ClipboardEntry>)->List<ClipboardEntry>): Deferred<Boolean> {
        val generation=clears.value.generation
        return scope.async(Dispatchers.IO) {
            loaded.await()
            mutex.withLock {
                if (generation!=clears.value.generation || !settings.state.value.clipboardHistory || !canCommit()) return@withLock false
                if (!applyPendingClear() || generation!=clears.value.generation || !readHistory()) return@withLock false
                val previous=snapshot.value
                val updated=change(previous)
                if (!settings.state.value.clipboardHistory || generation!=clears.value.generation || !canCommit()) return@withLock false
                if (updated==previous) return@withLock true
                if (!persistHistory(updated)) return@withLock false
                snapshot.value=updated
                true
            }
        }
    }

    fun add(text: String,sensitive: Boolean,canCommit: () -> Boolean = { true }): Deferred<Boolean>? {
        if (!settings.state.value.clipboardHistory || !ClipboardPrivacy.retain(text,sensitive)) return null
        return updateHistory(canCommit) { entries ->
            if (entries.any { it.text==text && it.pinned }) return@updateHistory entries
            val now=System.currentTimeMillis()
            val recent=unexpired(entries,now).filterNot { it.text==text }
            limitEntries(listOf(ClipboardEntry(text,now))+recent,settings.state.value.clipboardLimit)
        }
    }
    private fun unexpired(entries: List<ClipboardEntry>,now: Long) =
        entries.filter { it.pinned || now-it.time in 0..86_400_000L }

    private fun limitEntries(entries: List<ClipboardEntry>,limit: Int) =
        entries.filter { it.pinned } + entries.filterNot { it.pinned }.take(limit)

    fun togglePin(entry: ClipboardEntry) {
        updateHistory { entries ->
            if (entry !in entries ||
                (!entry.pinned && entries.count { it.pinned }>=20)) return@updateHistory entries
            limitEntries(entries.map {
                if (it==entry) it.copy(pinned=!it.pinned,time=System.currentTimeMillis()) else it
            },settings.state.value.clipboardLimit)
        }
    }
    fun remove(entry: ClipboardEntry) { updateHistory { entries -> entries.filterNot { it==entry } } }

    private fun applyPendingClear(): Boolean {
        val event=clears.value
        if (appliedClearEpoch==event.generation) return true
        if (event.lastFullClear>appliedClearEpoch) {
            file.delete()
            snapshot.value=emptyList()
            historyRead=true
        } else {
            if (!readHistory()) return false
            val previous=snapshot.value
            val pinned=previous.filter { it.pinned }
            if (pinned!=previous && !persistHistory(pinned)) return false
            snapshot.value=pinned
        }
        appliedClearEpoch=event.generation
        return true
    }

    fun clearUnpinned(): Deferred<Boolean> = clear(includePinned=false)

    @Synchronized private fun clear(includePinned: Boolean): Deferred<Boolean> {
        if (settings.state.value.clipboardHistory) clearedThrough=System.currentTimeMillis()
        clearScreenshots()
        val previous=clears.value
        val generation=previous.generation+1
        // A later ordinary clear must not hide an opt-out from a state flow collector.
        clears.value=ClearEvent(generation,if (includePinned) generation else previous.lastFullClear)
        return scope.async(Dispatchers.IO) { loaded.await(); mutex.withLock { applyPendingClear() } }
    }
}
