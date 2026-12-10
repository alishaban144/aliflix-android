package com.aliflix.app.account

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.MetadataChanges
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Account-scoped, realtime settings and complete subtitle payloads, including offline writes. */
internal class FirebasePlayerStateSync(
    context: Context,
    private val account: AccountRepository,
    scope: CoroutineScope,
    suspendedUid: kotlinx.coroutines.flow.StateFlow<String?>,
    private val db: FirebaseFirestore,
    private val onError: (Throwable) -> Unit,
) {
    private val appContext = context.applicationContext
    private val stores by lazy {
        mapOf(
            "playerPreferences" to appContext.getSharedPreferences("aliflix_player_settings", Context.MODE_PRIVATE),
            "subtitleChoices" to appContext.getSharedPreferences("native-subtitle-choice", Context.MODE_PRIVATE),
            "captionFiles" to appContext.getSharedPreferences("account-caption-files", Context.MODE_PRIVATE),
            "subtitleCorrections" to appContext.getSharedPreferences("subtitle-audio-corrections", Context.MODE_PRIVATE),
            "audioChoices" to appContext.getSharedPreferences("native-audio-choice", Context.MODE_PRIVATE),
            "seriesAudioChoices" to appContext.getSharedPreferences("serienstream-audio", Context.MODE_PRIVATE),
            "activityShelves" to appContext.getSharedPreferences("activity-shelves", Context.MODE_PRIVATE),
            "talkPreferences" to appContext.getSharedPreferences("aliflix-talk", Context.MODE_PRIVATE),
        )
    }
    private val scopes by lazy { appContext.getSharedPreferences("player-account-scopes", Context.MODE_PRIVATE) }
    @Volatile private var applying = false

    init {
        scope.launch {
            kotlinx.coroutines.flow.combine(account.state.map { it.uid }.distinctUntilChanged(), suspendedUid) { uid, suspended -> uid to suspended }.collectLatest { (uid, suspended) ->
                withContext(Dispatchers.IO) { switchScope(uid ?: "guest") }
                if (uid != null && uid != suspended) sync(uid)
            }
        }
    }

    fun forget(uid: String) {
        if (scopes.getString("active", null) == uid) switchScope("guest")
        scopes.edit().also { editor -> scopes.all.keys.filter { it.startsWith("$uid/") }.forEach { editor.remove(it) } }.apply()
    }

    private fun syncable(name:String,key:String)=name!="talkPreferences" || key in setOf("voice","keep-history")
    private fun encoded(value: Any?): String = JSONObject().put("type", if(value is Set<*>)"StringSet" else value?.javaClass?.simpleName ?: "Deleted")
        .put("value", if(value is Set<*>)org.json.JSONArray(value.toList()) else value ?: JSONObject.NULL).toString()

    private fun apply(store: SharedPreferences, key: String, raw: String) {
        val json = JSONObject(raw)
        val editor = store.edit()
        when (json.getString("type")) {
            "Deleted" -> editor.remove(key)
            "StringSet" -> { val rows=json.getJSONArray("value");editor.putStringSet(key,(0 until rows.length()).map { rows.getString(it) }.toSet()) }
            "Float" -> editor.putFloat(key, json.getDouble("value").toFloat())
            "Integer" -> editor.putInt(key, json.getInt("value"))
            "Long" -> editor.putLong(key, json.getLong("value"))
            "Boolean" -> editor.putBoolean(key, json.getBoolean("value"))
            else -> editor.putString(key, json.getString("value"))
        }
        editor.apply()
    }

    private fun switchScope(next: String) {
        val previous = scopes.getString("active", "guest") ?: "guest"
        if (next == previous) return
        applying = true
        try {
            stores.forEach { (name, store) ->
                val saved = JSONObject()
                store.all.forEach { (key, value) -> if (value != null&&syncable(name,key)) saved.put(key, encoded(value)) }
                scopes.edit().putString("$previous/$name", saved.toString()).apply()
                val restored = scopes.getString("$next/$name", null)
                // Guest choices may seed a first sign-in, but another user's data never does.
                if (restored != null || previous != "guest") {
                    store.edit().also { editor -> store.all.keys.filter { syncable(name,it) }.forEach(editor::remove) }.apply()
                    val json = JSONObject(restored ?: "{}")
                    json.keys().forEach { key -> apply(store, key, json.getString(key)) }
                }
            }
            scopes.edit().putString("active", next).apply()
        } finally { applying = false }
    }

    private suspend fun sync(uid: String) = coroutineScope {
        withContext(Dispatchers.IO) {
            stores
            scopes
        }
        val stores=this@FirebasePlayerStateSync.stores + ("tastePreferences" to appContext.getSharedPreferences("aliflix-ask-feedback-$uid",Context.MODE_PRIVATE))
        val changes = Channel<Pair<String, String>>(Channel.UNLIMITED)
        val listeners = mutableListOf<ListenerRegistration>()
        val callbacks = stores.map { (name, store) ->
            val callback = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (!applying && key != null && syncable(name,key)) {
                    scopes.edit().putBoolean("$uid/$name/$key/pending", true)
                        .putLong("$uid/$name/$key/local",maxOf(System.currentTimeMillis(),scopes.getLong("$uid/$name/$key/time",0L)+1,scopes.getLong("$uid/$name/$key/local",0L)+1)).apply()
                    changes.trySend(name to key)
                }
            }
            store.registerOnSharedPreferenceChangeListener(callback)
            store to callback
        }
        val user = db.collection("users").document(uid)
        fun timestampKey(name: String, key: String) = "$uid/$name/$key/time"
        suspend fun upload(name: String, key: String) {
            if (account.uid != uid) return
            val value = stores.getValue(name).all[key]
            val raw = encoded(value)
            val chunks = withContext(Dispatchers.Default) {
                val bytes=ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(raw.toByteArray(Charsets.UTF_8)) } }.toByteArray()
                Base64.encodeToString(bytes,Base64.NO_WRAP).chunked(180_000)
            }
            if (name == "subtitleCorrections") {
                val expected = scopes.getLong(timestampKey(name, key), 0L)
                val revision = maxOf(System.currentTimeMillis(), expected + 1L)
                val document = user.collection(name).document("$key~0")
                // Compare-and-set prevents a stale device from overwriting a correction or Reset.
                val accepted = db.runTransaction { transaction ->
                    val remote = transaction.get(document)
                    val version = remote.getLong("version") ?: 0L
                    if (version != expected) remote.getString("payload") to version else {
                        transaction.set(document, mapOf("key" to key, "part" to 0, "count" to 1,
                            "payload" to chunks.single(), "version" to revision))
                        null to revision
                    }
                }.await()
                if (account.uid != uid) return
                if (stores.getValue(name).getString(key, null) == value) {
                    accepted.first?.let { packed ->
                        val remoteRaw = GZIPInputStream(Base64.decode(packed, Base64.NO_WRAP).inputStream())
                            .bufferedReader(Charsets.UTF_8).use { it.readText() }
                        applying = true
                        try { apply(stores.getValue(name), key, remoteRaw) } finally { applying = false }
                    }
                    scopes.edit().putBoolean("$uid/$name/$key/pending", false).apply()
                }
                scopes.edit().putLong(timestampKey(name, key), accepted.second).apply()
                return
            }
            val timestamp = scopes.getLong("$uid/$name/$key/local",0L).takeIf { it>0 }
                ?: maxOf(System.currentTimeMillis(),scopes.getLong(timestampKey(name,key),0L)+1)
            require(chunks.size<=400)
            // Compare revisions on the server. A delayed offline write cannot
            // replace a newer preference saved on another device.
            val accepted=db.runTransaction { transaction ->
                val head=transaction.get(user.collection(name).document("$key~0"))
                val remoteVersion=head.getLong("version")?:0L
                if(remoteVersion>timestamp || (head.exists()&&!scopes.getBoolean("$uid/$name/$key/pending",false)))false else {
                    chunks.forEachIndexed { index, part -> transaction.set(user.collection(name).document("$key~$index"),mapOf(
                        "key" to key,"part" to index,"count" to chunks.size,"payload" to part,"version" to timestamp)) }
                    true
                }
            }.await()
            if(account.uid!=uid)return
            if(encoded(stores.getValue(name).all[key])==raw) {
                scopes.edit().putBoolean("$uid/$name/$key/pending",false).apply()
                if(accepted)scopes.edit().putLong(timestampKey(name,key),timestamp).apply()
                else {
                    val docs=user.collection(name).whereEqualTo("key",key).get().await().documents
                    if(account.uid!=uid)return
                    val head=docs.firstOrNull { it.getLong("part")==0L }
                    val version=head?.getLong("version")
                    val parts=docs.filter { it.getLong("version")==version }.sortedBy { it.getLong("part") }
                    if(version!=null&&parts.size==head.getLong("count")?.toInt()) {
                        val packed=parts.joinToString("") { it.getString("payload").orEmpty() }
                        val remoteRaw=GZIPInputStream(Base64.decode(packed,Base64.NO_WRAP).inputStream()).bufferedReader(Charsets.UTF_8).use { it.readText() }
                        applying=true
                        try { apply(stores.getValue(name),key,remoteRaw);scopes.edit().putLong(timestampKey(name,key),version).apply() }
                        finally { applying=false }
                    }
                }
            }
        }
        try {
            stores.forEach { (name, store) ->
                listeners += user.collection(name).addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
                    if (account.uid != uid) return@addSnapshotListener
                    if (error != null) { onError(error); return@addSnapshotListener }
                    if (snapshot == null || snapshot.metadata.hasPendingWrites()) return@addSnapshotListener
                    snapshot.documents.groupBy { it.getString("key") }.forEach group@ { (key, docs) ->
                        if (key == null || !syncable(name,key)) return@group
                        val head = docs.firstOrNull { it.getLong("part") == 0L } ?: return@group
                        val version = head.getLong("version") ?: return@group
                        if (scopes.getBoolean("$uid/$name/$key/pending", false)) {
                            if(name=="subtitleCorrections" || version<=scopes.getLong("$uid/$name/$key/local",0L)) {
                                changes.trySend(name to key);return@group
                            }
                            scopes.edit().putBoolean("$uid/$name/$key/pending",false).apply()
                        }
                        if (version <= scopes.getLong(timestampKey(name, key), 0L) && store.contains(key)) return@group
                        val count = head.getLong("count")?.toInt() ?: return@group
                        val parts = docs.filter { it.getLong("version") == version }.sortedBy { it.getLong("part") }
                        if (parts.size != count) return@group
                        launch {
                            try {
                                val raw=withContext(Dispatchers.Default) {
                                    val packed=parts.joinToString("") { it.getString("payload").orEmpty() }
                                    GZIPInputStream(Base64.decode(packed,Base64.NO_WRAP).inputStream()).bufferedReader(Charsets.UTF_8).use { it.readText() }
                                }
                                if(account.uid!=uid||version<scopes.getLong(timestampKey(name,key),0L)||
                                    (scopes.getBoolean("$uid/$name/$key/pending",false)&&version<=scopes.getLong("$uid/$name/$key/local",0L)))return@launch
                                applying=true
                                try { apply(store,key,raw);scopes.edit().putLong(timestampKey(name,key),version).apply() }
                                finally { applying=false }
                            } catch(cancelled:CancellationException){throw cancelled}
                            catch(error:Exception){onError(error)}
                        }
                    }
                    // Seed only absent cloud values after an authoritative server snapshot.
                    if (!snapshot.metadata.isFromCache) {
                        val remoteKeys = snapshot.documents.mapNotNull { it.getString("key") }.toSet()
                        store.all.keys.filter { syncable(name,it)&&it !in remoteKeys }.forEach { changes.trySend(name to it) }
                    }
                }
            }
            scopes.all.keys.filter { it.startsWith("$uid/")&&it.endsWith("/pending")&&scopes.getBoolean(it,false) }.forEach { pending ->
                val path=pending.removePrefix("$uid/").removeSuffix("/pending");val name=path.substringBefore('/')
                if(name in stores)changes.trySend(name to path.substringAfter('/'))
            }
            for ((name, key) in changes) {
                try { upload(name, key) } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    onError(error)
                    delay(30_000)
                    if (account.uid == uid) changes.trySend(name to key)
                }
            }
        } finally {
            callbacks.forEach { (store, callback) -> store.unregisterOnSharedPreferenceChangeListener(callback) }
            listeners.forEach { it.remove() }
            changes.close()
        }
    }
}
