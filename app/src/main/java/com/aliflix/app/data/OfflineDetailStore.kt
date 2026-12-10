package com.aliflix.app.data

import android.content.Context
import android.util.AtomicFile
import com.aliflix.app.model.Media
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** Durable title metadata is independent of the disposable image/network cache. */
internal class OfflineDetailStore(context: Context) {
    private val appContext = context.applicationContext
    private val directory by lazy { File(appContext.filesDir, "offline-details") }
    private val writes = Mutex()
    suspend fun load(item: Media): Media? = withContext(Dispatchers.IO) {
        runCatching { Media.fromJson(JSONObject(AtomicFile(file(item)).openRead().bufferedReader().use { it.readText() })) }.getOrNull()
    }
    suspend fun save(item: Media) = writes.withLock {
        withContext(Dispatchers.IO) {
            directory.mkdirs()
            val target = AtomicFile(file(item))
            val stream = target.startWrite()
            try { stream.write(item.toJson().toString().toByteArray(Charsets.UTF_8)); target.finishWrite(stream) }
            catch (error: Exception) { target.failWrite(stream); throw error }
        }
    }
    private fun file(item: Media) = File(directory, "${item.type.routeName}-${item.id}.json")
}
