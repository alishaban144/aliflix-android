package com.aliflix.app.account

import com.aliflix.app.model.PlaybackProviderId

import android.content.Context
import com.aliflix.app.data.LibraryMutation
import com.aliflix.app.data.LibraryStore
import com.aliflix.app.data.PlaybackProviderRepository
import com.aliflix.app.data.PlaybackProgress
import com.aliflix.app.data.PlaybackProgressMutation
import com.aliflix.app.data.PlaybackProgressStore
import com.aliflix.app.data.RamoflixConfig
import com.aliflix.app.data.isValidPlaybackProgress
import com.aliflix.app.data.mergePlaybackProgress
import com.aliflix.app.model.Media
import com.aliflix.app.model.PlaybackPreferences
import com.aliflix.app.model.PlaybackProvider
import com.aliflix.app.model.SubtitleLanguage
import com.aliflix.app.model.defaultGeneralPlaybackProvider
import com.aliflix.app.recommendation.RecommendationAiModel
import com.aliflix.app.recommendation.RecommendationStore
import com.google.android.gms.tasks.Task
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.QuerySnapshot
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import com.google.firebase.Timestamp
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

class FirebaseAccountSyncRepository(
    context: Context,
    private val accountRepository: AccountRepository,
    private val libraryStore: LibraryStore,
    private val playbackRepository: PlaybackProviderRepository,
    private val playbackProgressStore: PlaybackProgressStore,
    private val recommendationStore: RecommendationStore,
    parentScope: CoroutineScope,
    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance(),
) : AccountSyncRepository {
    private val appContext=context.applicationContext
    private val repositoryJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(repositoryJob + Dispatchers.Main.immediate)
    private val recentOutbox = context.getSharedPreferences("recent-play-outbox", Context.MODE_PRIVATE)
    private val recentWrites = mutableMapOf<String, Pair<Long, Task<*>>>()
    private val libraryOutbox = context.getSharedPreferences("account-library-outbox", Context.MODE_PRIVATE)
    private val snapshotStore = AccountLocalSnapshotStore(context)
    private val _state = MutableStateFlow<AccountSyncState>(AccountSyncState.SignedOut)
    override val state: StateFlow<AccountSyncState> = _state.asStateFlow()
    private val retrySignal = Channel<Unit>(capacity = Channel.CONFLATED)
    private val closed = AtomicBoolean(false)
    private val confirmedProgress = mutableMapOf<String, PlaybackProgress>()
    private val deletingUid = MutableStateFlow<String?>(null)
    private val pausedDeletionUid = MutableStateFlow<String?>(null)
    private var localSnapshotJob: Job? = null

    private val playerStateSync = FirebasePlayerStateSync(context, accountRepository, scope, deletingUid, firestore) { error ->
        _state.value = AccountSyncState.Error(syncErrorMessage(error))
    }

    init {
        scope.launch {
            combine(
                accountRepository.state.map { it.uid }.distinctUntilChanged(),
                deletingUid,
            ) { uid, deleting -> uid to deleting }
                .distinctUntilChanged()
                .collectLatest { (uid, deleting) ->
                    withContext(Dispatchers.IO) { snapshotStore.activeScope }
                    switchLocalScope(uid)
                    recommendationStore.migrateCloudflareDefaultForScope(uid?.let(AccountMergePolicy::userScope) ?: AccountMergePolicy.GUEST_SCOPE)
                    when {
                        uid == null -> {
                            pausedDeletionUid.value = null
                            deletingUid.value = null
                            _state.value = AccountSyncState.SignedOut
                        }
                        uid == deleting -> {
                            pausedDeletionUid.value = uid
                            _state.value = AccountSyncState.Syncing
                            awaitCancellation()
                        }
                        else -> {
                            pausedDeletionUid.value = null
                            runSignedInSession(uid)
                        }
                    }
                }
        }
    }

    override fun retry() {
        retrySignal.trySend(Unit)
    }

    override suspend fun deleteCloudAccountData(uid: String): AccountActionResult {
        if (accountRepository.uid != uid) {
            return AccountActionResult(false, "The signed-in account changed. Please try again.")
        }
        deletingUid.value = uid
        return try {
            withTimeout(DELETION_TIMEOUT_MILLIS) {
                pausedDeletionUid.first { it == uid }
                com.aliflix.app.talk.TalkAccountArchive.deleteAccount(appContext,uid)
                val user = userDocument(uid)
                AccountCloudDeletionPlan.collections.forEach { collection ->
                    deleteCollection(user.collection(collection))
                }
                val remaining = AccountCloudDeletionPlan.collections.firstOrNull { collection ->
                    !user.collection(collection).limit(1).get(Source.SERVER).await().isEmpty
                }
                check(remaining == null) {
                    "Cloud account data could not be fully removed."
                }
            }
            AccountActionResult(succeeded = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            deletingUid.value = null
            val message = when (error) {
                is FirebaseFirestoreException -> syncErrorMessage(error)
                else -> "Account data could not be deleted. Nothing on this device was removed."
            }
            _state.value = AccountSyncState.Error(message)
            AccountActionResult(succeeded = false, message = message)
        }
    }

    override suspend fun finishAccountDeletion(uid: String) {
        withContext(Dispatchers.Main.immediate) {
            val deletedScope = AccountMergePolicy.userScope(uid)
            if (snapshotStore.activeScope == deletedScope) {
                restoreGuestScope()
            }
            snapshotStore.remove(deletedScope)
            playerStateSync.forget(uid)
            recentOutbox.edit().also { editor -> recentOutbox.all.keys.filter { it.startsWith("$uid/") }.forEach { editor.remove(it) } }.apply()
            libraryOutbox.edit().also { editor -> libraryOutbox.all.keys.filter { it.startsWith("$uid/") }.forEach(editor::remove) }.apply()
            pausedDeletionUid.value = null
            deletingUid.value = null
            _state.value = AccountSyncState.SignedOut
        }
    }

    override suspend fun resumeAfterFailedAccountDeletion(uid: String) {
        com.aliflix.app.talk.TalkAccountArchive.get(appContext).refresh()
        withContext(Dispatchers.Main.immediate) {
            if (deletingUid.value == uid) {
                pausedDeletionUid.value = null
                deletingUid.value = null
                retrySignal.trySend(Unit)
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        saveActiveLocalSnapshot()
        scope.cancel()
    }

    private suspend fun runSignedInSession(uid: String) = coroutineScope {
        var latestRecent: QuerySnapshot? = null
        var initialReconciled = false
        val recentListener = userDocument(uid).collection(RECENT).addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
            if (accountRepository.uid != uid || deletingUid.value == uid || closed.get()) return@addSnapshotListener
            if (error != null) {
                _state.value = AccountSyncState.Error(syncErrorMessage(error))
                return@addSnapshotListener
            }
            if (snapshot == null) return@addSnapshotListener
            val pending = snapshot.documents.filter { it.metadata.hasPendingWrites() }.mapTo(HashSet()) { it.id }
            if (!snapshot.metadata.isFromCache) {
                if (pending.isEmpty()) latestRecent = snapshot
                settleOutbox(uid, RECENT, snapshot)
            }
            val limit = snapshot.tombstones()
            val preserveLocal = !initialReconciled || snapshot.metadata.isFromCache
            val current = libraryStore.snapshot()
            val recent = AccountMergePolicy.mergeRecent(
                current.recent.filter { preserveLocal || it.media.key in pending || recentOutbox.contains("$uid/${it.media.key}") },
                snapshot.toRecentList(excludePending = true),
            ).filterNot {
                (limit[it.media.key] ?: -1L) >= it.lastPlayedAtMillis ||
                    pendingDeletion(uid, RECENT, it.media.key, it.lastPlayedAtMillis)
            }
            if (recent != current.recent) {
                libraryStore.applySyncedSnapshot(current.copy(recent = recent))
                saveLocalSnapshotSoon()
            }
        }
        val mutationJobs = listOf(
            launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { collectLibraryMutations(uid) },
            launch { collectSettingsMutations(uid) },
            launch { collectPlaybackProgressMutations(uid) },
            launch {
                flushRecentOutbox(uid)
                while (true) {
                    kotlinx.coroutines.delay(PROGRESS_CLOUD_INTERVAL_MILLIS)
                    playbackProgressStore.snapshot().forEach { writeProgressIfNewer(uid, it).observeWriteResult(uid) }
                    flushLibraryOutbox(uid)
                    flushRecentOutbox(uid)
                }
            },
        )
        val listeners = mutableListOf<ListenerRegistration>()
        var retryDelayMillis = 2_000L
        try {
            while (true) {
                listeners.forEach(ListenerRegistration::remove)
                listeners.clear()
                _state.value = AccountSyncState.Syncing
                try {
                    reconcileInitialState(uid, { latestRecent }) {
                        initialReconciled = true
                        listeners += attachRemoteListeners(uid)
                    }
                    _state.value = AccountSyncState.Synced
                    retryDelayMillis = 2_000L
                    retrySignal.receive()
                    continue
                } catch (cancelled: CancellationException) {
                    if (cancelled !is TimeoutCancellationException) throw cancelled
                    _state.value = AccountSyncState.Error(syncErrorMessage(cancelled))
                    withTimeoutOrNull(retryDelayMillis) { retrySignal.receive() }
                    retryDelayMillis = (retryDelayMillis * 2).coerceAtMost(60_000L)
                } catch (error: Exception) {
                    _state.value = AccountSyncState.Error(syncErrorMessage(error))
                    val manuallyRetried = withTimeoutOrNull(retryDelayMillis) {
                        retrySignal.receive()
                    } != null
                    if (!manuallyRetried) {
                        retryDelayMillis = (retryDelayMillis * 2).coerceAtMost(60_000L)
                    }
                }
            }
        } finally {
            recentListener.remove()
            listeners.forEach(ListenerRegistration::remove)
            mutationJobs.forEach(Job::cancel)
            saveActiveLocalSnapshot()
        }
    }

    private suspend fun reconcileInitialState(uid: String, latestRecent: () -> QuerySnapshot?, onHydrated: () -> Unit) {
        val fetched = withTimeout(INITIAL_SYNC_TIMEOUT_MILLIS) { fetchCloudSnapshot(uid) }
        val cloud = latestRecent()?.let { fetched.copy(
            library = fetched.library.copy(recent = it.toRecentList()), removedRecent = it.tombstones(),
        ) } ?: fetched
        val mergedLibrary = AccountMergePolicy.mergeLibrary(libraryStore.snapshot(), cloud.library).let { merged -> merged.copy(
            myList=overlayLibraryOutbox(uid,MY_LIST,merged.myList.filterNot { it.key in cloud.removedMyList }),
            favorites=overlayLibraryOutbox(uid,FAVORITES,merged.favorites.filterNot { it.key in cloud.removedFavorites }),
            recent=merged.recent.filterNot { (cloud.removedRecent[it.media.key]?:-1)>=it.lastPlayedAtMillis || pendingDeletion(uid,RECENT,it.media.key,it.lastPlayedAtMillis) },
        ) }
        val mergedProgress = mergePlaybackProgress(playbackProgressStore.snapshot(), cloud.playbackProgress)
            .filterNot { (cloud.removedProgress[it.key]?:-1)>=it.updatedAtMillis || pendingDeletion(uid,PROGRESS,it.key,it.updatedAtMillis) }
        val localSettings = currentSettingsSnapshot()
        val mergedSettings = AccountMergePolicy.resolveSettings(localSettings, cloud.settings)
        val recentImports = queueInitialImports(uid, mergedLibrary, cloud.library)
        libraryStore.applySyncedSnapshot(mergedLibrary)
        playbackProgressStore.applySyncedEntries(mergedProgress)
        applySettingsSnapshot(mergedSettings)
        saveActiveLocalSnapshot()
        // Subscribe before uploading the backlog; hundreds of sequential progress
        // transactions must not delay changes arriving from another device.
        onHydrated()
        flushLibraryOutbox(uid)

        withTimeout(INITIAL_SYNC_TIMEOUT_MILLIS) {
            uploadMergedSnapshot(uid, recentImports, mergedProgress, mergedSettings)
        }
    }

    private suspend fun fetchCloudSnapshot(uid: String): CloudAccountSnapshot = coroutineScope {
        val user = userDocument(uid)
        val myList = async { user.collection(MY_LIST).get().await() }
        val favorites = async { user.collection(FAVORITES).get().await() }
        val recent = async { user.collection(RECENT).get().await() }
        val playbackProgress = async { user.collection(PROGRESS).get().await() }
        val settings = async {
            user.collection(SETTINGS).document(MAIN_DOCUMENT).get().await()
                .takeIf(DocumentSnapshot::exists)
                ?.toSettingsSnapshot()
        }
        CloudAccountSnapshot(
            library = LibrarySnapshot(
                myList = myList.await().toMediaList(),
                favorites = favorites.await().toMediaList(),
                recent = recent.await().toRecentList(),
            ),
            playbackProgress = playbackProgress.await().toPlaybackProgressList(),
            settings = settings.await(),
            removedMyList=myList.await().tombstones().keys,
            removedFavorites=favorites.await().tombstones().keys,
            removedRecent=recent.await().tombstones(),
            removedProgress=playbackProgress.await().tombstones(),
        )
    }

    private suspend fun uploadMergedSnapshot(
        uid: String,
        recentChanges: List<RecentMediaEntry>,
        playbackProgress: List<PlaybackProgress>,
        settings: AccountSettingsSnapshot,
    ) {
        val user = userDocument(uid)
        val writes = mutableListOf<PendingSet>()
        recentChanges.forEach { entry -> writeRecentIfNewer(uid, entry).await() }
        playbackProgress.forEach { progress ->
            writeProgressIfNewer(uid, progress).await()
        }
        writeSettingsIfNewer(uid,settings).await()
        accountRepository.state.value.user?.let { account ->
            writes += PendingSet(
                reference = user.collection(PROFILE).document(MAIN_DOCUMENT),
                data = mapOf(
                    "uid" to account.uid,
                    "email" to account.email,
                    "photoUrl" to account.photoUrl,
                    "providerIds" to account.providerIds.sorted(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
                merge = true,
            )
        }
        writes.chunked(MAX_BATCH_WRITES).forEach { chunk ->
            val batch = firestore.batch()
            chunk.forEach { write ->
                if (write.merge) {
                    batch.set(write.reference, write.data, SetOptions.merge())
                } else {
                    batch.set(write.reference, write.data)
                }
            }
            batch.commit().await()
        }
    }

    private fun attachRemoteListeners(uid: String): List<ListenerRegistration> {
        val user = userDocument(uid)
        return listOf(
            user.collection(MY_LIST).addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
                handleCollectionSnapshot(uid, MY_LIST, snapshot, error) { media ->
                    libraryStore.applySyncedSnapshot(libraryStore.snapshot().copy(myList = overlayLibraryOutbox(uid,MY_LIST,media)))
                }
            },
            user.collection(FAVORITES).addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
                handleCollectionSnapshot(uid, FAVORITES, snapshot, error) { media ->
                    libraryStore.applySyncedSnapshot(libraryStore.snapshot().copy(favorites = overlayLibraryOutbox(uid,FAVORITES,media)))
                }
            },
            user.collection(PROGRESS).addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
                if (!validRemoteSnapshot(uid, snapshot, error)) return@addSnapshotListener
                settleOutbox(uid,PROGRESS,snapshot!!)
                playbackProgressStore.applySyncedEntries(
                    mergePlaybackProgress(
                        playbackProgressStore.snapshot().filterNot { (snapshot!!.tombstones()[it.key]?:-1)>=it.updatedAtMillis || pendingDeletion(uid,PROGRESS,it.key,it.updatedAtMillis) },
                        snapshot!!.toPlaybackProgressList(),
                    ).filterNot { pendingDeletion(uid,PROGRESS,it.key,it.updatedAtMillis) },
                )
                saveLocalSnapshotSoon()
                _state.value = AccountSyncState.Synced
            },
            user.collection(SETTINGS).document(MAIN_DOCUMENT)
                .addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
                    if (accountRepository.uid != uid) return@addSnapshotListener
                    if (error != null) {
                        _state.value = AccountSyncState.Error(syncErrorMessage(error))
                        return@addSnapshotListener
                    }
                    if (
                        snapshot == null ||
                        snapshot.metadata.hasPendingWrites()
                    ) return@addSnapshotListener
                    val remote = snapshot.takeIf(DocumentSnapshot::exists)?.toSettingsSnapshot()
                        ?: return@addSnapshotListener
                    val resolved = AccountMergePolicy.resolveSettings(
                        currentSettingsSnapshot(),
                        remote,
                    )
                    applySettingsSnapshot(resolved)
                    saveLocalSnapshotSoon()
                    _state.value = AccountSyncState.Synced
                },
        )
    }

    private fun handleCollectionSnapshot(
        uid: String,
        collection:String,
        snapshot: QuerySnapshot?,
        error: FirebaseFirestoreException?,
        apply: (List<Media>) -> Unit,
    ) {
        if (!validRemoteSnapshot(uid, snapshot, error)) return
        settleOutbox(uid,collection,snapshot!!)
        apply(snapshot!!.toMediaList())
        saveLocalSnapshotSoon()
        _state.value = AccountSyncState.Synced
    }

    private fun validRemoteSnapshot(
        uid: String,
        snapshot: QuerySnapshot?,
        error: FirebaseFirestoreException?,
    ): Boolean {
        if (accountRepository.uid != uid) return false
        if (error != null) {
            _state.value = AccountSyncState.Error(syncErrorMessage(error))
            return false
        }
        return snapshot != null && !snapshot.metadata.hasPendingWrites()
    }

    private suspend fun collectLibraryMutations(uid: String) {
        libraryStore.mutations.collect { mutation ->
            if (accountRepository.uid != uid) return@collect
            saveLocalSnapshotSoon()
            when (mutation) {
                is LibraryMutation.MyListChanged -> {
                    writeLibraryChange(uid,MY_LIST,mutation.media,mutation.added,mutation.metadataOnly)
                }
                is LibraryMutation.FavoriteChanged -> {
                    writeLibraryChange(uid,FAVORITES,mutation.media,mutation.added,mutation.metadataOnly)
                }
                is LibraryMutation.RecentPlayed -> writeRecentIfNewer(uid, mutation.entry, mutation.metadataOnly)
                is LibraryMutation.RecentRemoved -> {
                    recentOutbox.edit().remove("$uid/${mutation.mediaKey}").apply()
                    writeDeletion(uid,RECENT,mutation.mediaKey)
                }
                is LibraryMutation.RecentCleared -> {
                    recentOutbox.edit().also { editor -> recentOutbox.all.keys.filter { it.startsWith("$uid/") }.forEach(editor::remove) }.apply()
                    com.google.android.gms.tasks.Tasks.whenAll(mutation.mediaKeys.map { writeDeletion(uid,RECENT,it) })
                }
            }.observeWriteResult(uid)
        }
    }

    private fun flushRecentOutbox(uid: String) {
        recentOutbox.all.filterKeys { it.startsWith("$uid/") }.values.forEach { raw ->
            runCatching {
                val json = org.json.JSONObject(raw as String)
                val entry = RecentMediaEntry(Media.fromJson(json.getJSONObject("media")), json.getLong("time"))
                writeRecentIfNewer(uid, entry).observeWriteResult(uid)
            }
        }
    }

    private fun writeRecentIfNewer(uid: String, entry: RecentMediaEntry, metadataOnly: Boolean = false): Task<*> {
        val outboxKey = "$uid/${entry.media.key}"
        if (!metadataOnly) {
            recentWrites[outboxKey]?.takeIf { !it.second.isComplete && it.first >= entry.lastPlayedAtMillis }?.let { return it.second }
            val queuedTime = recentOutbox.getString(outboxKey, null)
                ?.let { runCatching { org.json.JSONObject(it).optLong("time") }.getOrNull() } ?: 0L
            if (entry.lastPlayedAtMillis > queuedTime) {
                val raw = org.json.JSONObject().put("media", entry.media.toJson()).put("time", entry.lastPlayedAtMillis).toString()
                recentOutbox.edit().putString(outboxKey, raw).apply()
            }
        }
        val document = userDocument(uid).collection(RECENT).document(entry.media.key)
        val task = firestore.runTransaction { transaction ->
            val existing = transaction.get(document)
            if(existing.getBoolean("deleted")==true&&(existing.getLong("updatedAtMillis")?:0)>=entry.lastPlayedAtMillis)return@runTransaction
            val lastPlayed = existing.getLong("lastPlayedAtMillis") ?: existing.getTimestamp("lastPlayedAt")?.toDate()?.time ?: 0L
            if (metadataOnly) {
                if (existing.exists()) transaction.set(document, mediaDocument(entry.media), SetOptions.merge())
            } else if (entry.lastPlayedAtMillis > lastPlayed) {
                transaction.set(document, recentDocument(entry, useServerTimestamp = false))
            }
        }
        if (!metadataOnly) {
            recentWrites[outboxKey] = entry.lastPlayedAtMillis to task
            task.addOnCompleteListener {
                if (recentWrites[outboxKey]?.second === task) recentWrites.remove(outboxKey)
            }
        }
        return task
    }

    private suspend fun collectSettingsMutations(uid: String) {
        merge(playbackRepository.mutations, recommendationStore.mutations).collect {
            if (accountRepository.uid != uid) return@collect
            val settings = currentSettingsSnapshot()
            saveLocalSnapshotSoon()
            writeSettingsIfNewer(uid,settings).observeWriteResult(uid)
        }
    }

    private suspend fun collectPlaybackProgressMutations(uid: String) {
        val lastCloudWriteAt = mutableMapOf<String, Long>()
        playbackProgressStore.mutations.collect { mutation ->
            if (accountRepository.uid != uid) return@collect
            saveLocalSnapshotSoon()
            when (mutation) {
                is PlaybackProgressMutation.Changed -> {
                    val progress = mutation.progress
                    val lastWrite = lastCloudWriteAt[progress.key] ?: 0L
                    if (
                        mutation.urgentCloudSync ||
                        progress.updatedAtMillis - lastWrite >= PROGRESS_CLOUD_INTERVAL_MILLIS
                    ) {
                        lastCloudWriteAt[progress.key] = progress.updatedAtMillis
                        writeProgressIfNewer(uid, progress).observeWriteResult(uid)
                    }
                }
                is PlaybackProgressMutation.Removed -> {
                    mutation.progressKeys.forEach { key ->
                        lastCloudWriteAt.remove(key)
                        confirmedProgress.remove("$uid:$key")
                        writeDeletion(uid,PROGRESS,key).observeWriteResult(uid)
                    }
                }
            }
        }
    }

    // Compare playback timestamps atomically. Offline state is already durable in the
    // existing progress store and retried by this session/startup, never a blind queued set.
    private fun writeProgressIfNewer(uid: String, progress: PlaybackProgress): Task<Boolean> {
        val cacheKey = "$uid:${progress.key}"
        if (confirmedProgress[cacheKey] == progress) return com.google.android.gms.tasks.Tasks.forResult(false)
        val document = userDocument(uid).collection(PROGRESS).document(progress.key)
        return firestore.runTransaction { transaction ->
            val snapshot=transaction.get(document)
            if(snapshot.getBoolean("deleted")==true&&(snapshot.getLong("updatedAtMillis")?:0)>=progress.updatedAtMillis)return@runTransaction false
            val remote = snapshot.toPlaybackProgress()
            val winner = mergePlaybackProgress(listOf(progress), listOfNotNull(remote)).firstOrNull()
            if (winner == progress && remote != progress) {
                transaction.set(document, progressDocument(progress, useServerTimestamp = false))
                true
            } else false
        }.addOnSuccessListener {
            if (accountRepository.uid == uid) confirmedProgress[cacheKey] = progress
        }
    }

    private fun Task<*>.observeWriteResult(uid: String): Task<*> =
        addOnFailureListener { error ->
            if (accountRepository.uid == uid) {
                _state.value = AccountSyncState.Error(syncErrorMessage(error))
            }
        }.addOnSuccessListener {
            if (accountRepository.uid == uid) _state.value = AccountSyncState.Synced
        }

    private fun switchLocalScope(targetUid: String?) {
        val activeScope = snapshotStore.activeScope
        val targetScope = targetUid?.let(AccountMergePolicy::userScope)
            ?: AccountMergePolicy.GUEST_SCOPE
        if (activeScope == targetScope) return
        snapshotStore.save(activeScope, currentLocalSnapshot())
        val transition = AccountMergePolicy.scopeTransition(
            activeScope = activeScope,
            targetUid = targetUid,
            existingUserScopes = snapshotStore.existingUserScopes(),
        )
        val restored = snapshotStore.load(transition.scopeToRestore)
        if (restored != null) {
            libraryStore.applySyncedSnapshot(restored.library)
            playbackProgressStore.applySyncedEntries(restored.playbackProgress)
            applySettingsSnapshot(restored.settings)
        } else {
            libraryStore.applySyncedSnapshot(LibrarySnapshot())
            playbackProgressStore.applySyncedEntries(emptyList())
        }
        snapshotStore.setActiveScope(targetScope)
        snapshotStore.save(targetScope, currentLocalSnapshot())
    }

    private fun restoreGuestScope() {
        val guest = snapshotStore.load(AccountMergePolicy.GUEST_SCOPE)
        if (guest != null) {
            libraryStore.applySyncedSnapshot(guest.library)
            playbackProgressStore.applySyncedEntries(guest.playbackProgress)
            applySettingsSnapshot(guest.settings)
        } else {
            libraryStore.applySyncedSnapshot(LibrarySnapshot())
            playbackProgressStore.applySyncedEntries(emptyList())
        }
        snapshotStore.setActiveScope(AccountMergePolicy.GUEST_SCOPE)
        snapshotStore.save(AccountMergePolicy.GUEST_SCOPE, currentLocalSnapshot())
    }

    private suspend fun deleteCollection(collection: com.google.firebase.firestore.CollectionReference) {
        while (true) {
            val snapshot = collection.limit(MAX_BATCH_WRITES.toLong()).get(Source.SERVER).await()
            if (snapshot.isEmpty) return
            val batch = firestore.batch()
            snapshot.documents.forEach { document -> batch.delete(document.reference) }
            batch.commit().await()
        }
    }

    private fun saveActiveLocalSnapshot() {
        snapshotStore.save(snapshotStore.activeScope, currentLocalSnapshot())
    }

    private fun saveLocalSnapshotSoon() {
        if (localSnapshotJob?.isActive == true) return
        localSnapshotJob = scope.launch {
            kotlinx.coroutines.delay(250)
            saveActiveLocalSnapshot()
        }
    }

    private fun currentLocalSnapshot() = AccountLocalSnapshot(
        library = libraryStore.snapshot(),
        playbackProgress = playbackProgressStore.snapshot(),
        settings = currentSettingsSnapshot(),
    )

    private fun currentSettingsSnapshot(): AccountSettingsSnapshot {
        val playback = playbackRepository.preferences.value
        return AccountSettingsSnapshot(
            generalProvider = playback.effectiveGeneralProvider.name,
            ramoflixUrl = playback.ramoflixConfig.baseUrl,
            moviepireUrl = playback.moviepireBaseUrl,
            dorabyUrl = LEGACY_DORABY_URL,
            askAliflixEnabled = recommendationStore.enabled.value,
            recommendationAiModel = recommendationStore.aiModel.value.workerValue,
            updatedAtMillis = maxOf(
                playbackRepository.updatedAtMillis.value,
                recommendationStore.updatedAtMillis.value,
            ),
            preferredSubtitleLanguage = playback.preferredSubtitleLanguage.code,
            autoDisplaySubtitles = playback.autoDisplaySubtitles,
            hasExplicitLocalValues = playbackRepository.hasExplicitValues ||
                recommendationStore.hasExplicitValues,
        )
    }

    private fun applySettingsSnapshot(settings: AccountSettingsSnapshot) {
        val normalizedRamoflix = RamoflixConfig.normalizeBaseUrl(settings.ramoflixUrl)
            ?.takeUnless(RamoflixConfig::isLegacyRamoflixUrl)
            ?: RamoflixConfig.DEFAULT_URL
        val playback = PlaybackPreferences(
            generalProvider = PlaybackProvider.fromStoredValue(settings.generalProvider)
                ?: defaultGeneralPlaybackProvider(),
            ramoflixConfig = RamoflixConfig(normalizedRamoflix),
            moviepireBaseUrl = RamoflixConfig.normalizeBaseUrl(settings.moviepireUrl)
                ?: PlaybackProviderId.MOVIEPIRE.defaultBaseUrl,
            preferredSubtitleLanguage = SubtitleLanguage.fromCode(
                settings.preferredSubtitleLanguage,
            ),
            autoDisplaySubtitles = settings.autoDisplaySubtitles,
        )
        playbackRepository.applySyncedPreferences(playback, settings.updatedAtMillis)
        recommendationStore.applySyncedSettings(
            enabled = settings.askAliflixEnabled,
            model = RecommendationAiModel.fromWorkerValue(settings.recommendationAiModel),
            updatedAtMillis = settings.updatedAtMillis,
        )
    }

    private fun userDocument(uid: String) = firestore.collection(USERS).document(uid)
    private fun settleOutbox(uid:String,collection:String,snapshot:QuerySnapshot) {
        if(snapshot.metadata.isFromCache)return
        val remote=snapshot.documents.filterNot { it.metadata.hasPendingWrites() }.associateBy { it.id }
        val prefix="$uid/$collection/"
        val editor=libraryOutbox.edit()
        libraryOutbox.all.filterKeys { it.startsWith(prefix) }.forEach { (key,raw) ->
            val json=runCatching { org.json.JSONObject(raw as String) }.getOrNull()?:return@forEach
            val doc=remote[key.removePrefix(prefix)]?:return@forEach
            val version=maxOf(doc.getLong("updatedAtMillis")?:0,doc.getLong("lastPlayedAtMillis")?:0)
            val time=json.optLong("time")
            if(json.optBoolean("seed")||version>time||(version==time&&(doc.getBoolean("deleted")==true)==json.optBoolean("deleted")))editor.remove(key)
        }
        editor.apply()
        if(collection==RECENT) {
            val recentEditor=recentOutbox.edit()
            recentOutbox.all.filterKeys { it.startsWith("$uid/") }.forEach { (key,raw) ->
                val json=runCatching { org.json.JSONObject(raw as String) }.getOrNull()?:return@forEach
                val doc=remote[key.removePrefix("$uid/")]?:return@forEach
                if(maxOf(doc.getLong("updatedAtMillis")?:0,doc.getLong("lastPlayedAtMillis")?:0)>=json.optLong("time"))recentEditor.remove(key)
            }
            recentEditor.apply()
        }
    }
    private fun queueInitialImports(uid:String,merged:LibrarySnapshot,cloud:LibrarySnapshot):List<RecentMediaEntry> {
        val editor=libraryOutbox.edit()
        listOf(Triple(MY_LIST,merged.myList,cloud.myList),Triple(FAVORITES,merged.favorites,cloud.favorites)).forEach { (collection,local,remote) ->
            val known=remote.map { it.key }.toSet()
            local.filterNot { it.key in known }.forEach { media ->
                val key="$uid/$collection/${media.key}"
                if(!libraryOutbox.contains(key))editor.putString(key,org.json.JSONObject().put("time",System.currentTimeMillis())
                    .put("seed",true).put("deleted",false).put("media",media.toJson()).toString())
            }
        }
        editor.apply()
        val cloudRecent = cloud.recent.associateBy { it.media.key }
        val recentImports = merged.recent.filter {
            it.lastPlayedAtMillis > (cloudRecent[it.media.key]?.lastPlayedAtMillis ?: -1L)
        }
        val recentEditor=recentOutbox.edit()
        recentImports.forEach { entry ->
            val key="$uid/${entry.media.key}"
            if(!recentOutbox.contains(key))recentEditor.putString(key,org.json.JSONObject().put("media",entry.media.toJson()).put("time",entry.lastPlayedAtMillis).toString())
        }
        recentEditor.apply()
        return recentImports
    }
    private fun flushLibraryOutbox(uid:String) {
        scope.launch(Dispatchers.Default) {
            libraryOutbox.all.filterKeys { it.startsWith("$uid/") }.forEach { (key,raw) ->
                if(accountRepository.uid!=uid||deletingUid.value==uid)return@launch
                val path=key.removePrefix("$uid/")
                runCatching { replayLibraryChange(uid,path.substringBefore('/'),path.substringAfter('/'),raw as String).observeWriteResult(uid) }
            }
        }
    }
    private fun pendingDeletion(uid:String,collection:String,id:String,time:Long):Boolean = libraryOutbox.getString("$uid/$collection/$id",null)?.let {
        val json=org.json.JSONObject(it);json.optBoolean("deleted")&&json.optLong("time")>=time
    }?:false
    private fun writeDeletion(uid:String,collection:String,id:String):Task<*> {
        val raw=org.json.JSONObject().put("time",System.currentTimeMillis()).put("deleted",true).toString()
        libraryOutbox.edit().putString("$uid/$collection/$id",raw).apply()
        return replayLibraryChange(uid,collection,id,raw)
    }
    private fun overlayLibraryOutbox(uid:String,collection:String,remote:List<Media>):List<Media> {
        val deletedIds = mutableSetOf<String>()
        val pendingAdds = mutableListOf<Pair<Long, Media>>()
        libraryOutbox.all.filterKeys { it.startsWith("$uid/$collection/") }.forEach { (key,raw) -> runCatching {
            val json=org.json.JSONObject(raw as String);val id=key.substringAfterLast('/')
            if(json.optBoolean("deleted"))deletedIds.add(id)
            else pendingAdds.add(json.optLong("time") to Media.fromJson(json.getJSONObject("media")))
        } }
        val sortedPending = pendingAdds
            .sortedByDescending { it.first }
            .map { it.second }
            .distinctBy { it.key }
        val pendingIds = sortedPending.mapTo(mutableSetOf()) { it.key }
        val remainingRemote = remote.filterNot { it.key in deletedIds || it.key in pendingIds }
        return sortedPending + remainingRemote
    }
    private fun writeLibraryChange(uid:String,collection:String,media:Media,added:Boolean,metadataOnly:Boolean):Task<*> {
        val document=userDocument(uid).collection(collection).document(media.key)
        if(metadataOnly)return firestore.runTransaction { transaction ->
            val remote=transaction.get(document)
            if(remote.exists()&&remote.getBoolean("deleted")!=true)transaction.set(document,mediaDocument(media),SetOptions.merge())
        }
        val key="$uid/$collection/${media.key}"
        val previous=libraryOutbox.getString(key,null)?.let { org.json.JSONObject(it).optLong("time") }?:0L
        val raw=org.json.JSONObject().put("time",maxOf(System.currentTimeMillis(),previous+1)).put("deleted",!added).put("media",media.toJson()).toString()
        libraryOutbox.edit().putString(key,raw).apply()
        return replayLibraryChange(uid,collection,media.key,raw)
    }
    private fun replayLibraryChange(uid:String,collection:String,id:String,raw:String):Task<*> {
        val json=org.json.JSONObject(raw);val time=json.getLong("time");val document=userDocument(uid).collection(collection).document(id)
        return firestore.runTransaction { transaction ->
            val remote=transaction.get(document)
            val version=maxOf(remote.getLong("updatedAtMillis")?:0,remote.getLong("lastPlayedAtMillis")?:0)
            if(remote.exists()&&(json.optBoolean("seed")||version>time||(version==time&&(remote.getBoolean("deleted")==true)==json.getBoolean("deleted"))))remote else {
                val data=if(json.getBoolean("deleted"))deletionDocument() else {
                    val existingAddedAt = remote.takeIf { it.exists() && it.getBoolean("deleted") != true }?.getLong("addedAtMillis")
                    mediaDocument(Media.fromJson(json.getJSONObject("media"))) + mapOf("addedAtMillis" to (existingAddedAt ?: time))
                }
                transaction.set(document,data+mapOf("updatedAtMillis" to time));null
            }
        }
    }
    private fun deletionDocument()=mapOf("deleted" to true,"updatedAtMillis" to System.currentTimeMillis(),"updatedAt" to FieldValue.serverTimestamp())
    private fun writeSettingsIfNewer(uid:String,settings:AccountSettingsSnapshot)=firestore.runTransaction { transaction ->
        val document=userDocument(uid).collection(SETTINGS).document(MAIN_DOCUMENT)
        val remote=transaction.get(document)
        if((remote.getLong("updatedAtMillis")?:0)<=settings.updatedAtMillis)transaction.set(document,settingsDocument(settings),SetOptions.merge())
    }

    private fun mediaDocument(media: Media): Map<String, Any?> = mapOf(
        "mediaKey" to media.key,
        "tmdbId" to media.id,
        "mediaType" to media.type.routeName,
        "title" to media.title,
        "mediaJson" to media.toJson().toString(),
        "updatedAt" to FieldValue.serverTimestamp(),
    )

    private fun recentDocument(
        entry: RecentMediaEntry,
        useServerTimestamp: Boolean,
    ): Map<String, Any?> = mediaDocument(entry.media) + mapOf(
        "lastPlayedAt" to if (useServerTimestamp) {
            FieldValue.serverTimestamp()
        } else {
            Timestamp(Date(entry.lastPlayedAtMillis))
        },
        "lastPlayedAtMillis" to entry.lastPlayedAtMillis,
    )

    private fun settingsDocument(settings: AccountSettingsSnapshot): Map<String, Any?> = mapOf(
        "generalPlaybackProvider" to settings.generalProvider,
        "customRamoflixUrl" to settings.ramoflixUrl,
        "customMoviepireUrl" to settings.moviepireUrl,
        "customDorabyUrl" to settings.dorabyUrl,
        "askAliflixEnabled" to settings.askAliflixEnabled,
        "recommendationAiModel" to settings.recommendationAiModel,
        "preferredSubtitleLanguage" to settings.preferredSubtitleLanguage,
        "autoDisplaySubtitles" to settings.autoDisplaySubtitles,
        "updatedAt" to FieldValue.serverTimestamp(),
        "updatedAtMillis" to settings.updatedAtMillis,
    )

    private fun progressDocument(
        progress: PlaybackProgress,
        useServerTimestamp: Boolean,
    ): Map<String, Any?> = mapOf(
        "progressKey" to progress.key,
        "mediaKey" to progress.media.key,
        "mediaJson" to progress.media.toJson().toString(),
        "mediaId" to progress.media.id,
        "mediaType" to progress.media.type.routeName,
        "seasonNumber" to progress.seasonNumber,
        "episodeNumber" to progress.episodeNumber,
        "episodeTitle" to progress.episodeTitle,
        "positionSeconds" to progress.positionSeconds,
        "durationSeconds" to progress.durationSeconds,
        "completed" to progress.completed,
        "completionVersion" to 2,
        "explicitlyRestarted" to progress.explicitlyRestarted,
        "updatedAt" to if (useServerTimestamp) {
            FieldValue.serverTimestamp()
        } else {
            Timestamp(Date(progress.updatedAtMillis))
        },
        "updatedAtMillis" to progress.updatedAtMillis,
    )

    private fun syncErrorMessage(error: Throwable): String = when {
        error is FirebaseFirestoreException &&
            error.code == FirebaseFirestoreException.Code.PERMISSION_DENIED ->
            "Cloud sync does not have permission to access this account's data."
        error is FirebaseFirestoreException &&
            error.code == FirebaseFirestoreException.Code.UNAUTHENTICATED ->
            "Sign in again to resume cloud sync."
        error is FirebaseFirestoreException &&
            error.code in setOf(
                FirebaseFirestoreException.Code.UNAVAILABLE,
                FirebaseFirestoreException.Code.DEADLINE_EXCEEDED,
            ) -> "Cloud sync is offline. Your changes remain safely on this device."
        else -> "Cloud sync is temporarily unavailable. Your local Aliflix data is unchanged."
    }

    private data class CloudAccountSnapshot(
        val library: LibrarySnapshot,
        val playbackProgress: List<PlaybackProgress>,
        val settings: AccountSettingsSnapshot?,
        val removedMyList:Set<String>,
        val removedFavorites:Set<String>,
        val removedRecent:Map<String,Long>,
        val removedProgress:Map<String,Long>,
    )

    private data class PendingSet(
        val reference: DocumentReference,
        val data: Map<String, Any?>,
        val merge: Boolean = false,
    )

    private companion object {
        const val USERS = "users"
        const val PROFILE = "profile"
        const val MY_LIST = "myList"
        const val FAVORITES = "favorites"
        const val RECENT = "recent"
        const val PROGRESS = "progress"
        const val SETTINGS = "settings"
        const val MAIN_DOCUMENT = "main"
        const val MAX_BATCH_WRITES = 400
        const val INITIAL_SYNC_TIMEOUT_MILLIS = 20_000L
        const val DELETION_TIMEOUT_MILLIS = 60_000L
        const val PROGRESS_CLOUD_INTERVAL_MILLIS = 5_000L
    }
}

private const val LEGACY_DORABY_URL = "https://doraby.com/"

private fun QuerySnapshot.toMediaList(): List<Media> = documents.mapNotNull { document ->
    val media = document.toMedia() ?: return@mapNotNull null
    val timestamp = document.getLong("addedAtMillis")
        ?: document.getLong("updatedAtMillis")
        ?: document.getTimestamp("updatedAt")?.toDate()?.time
        ?: 0L
    timestamp to media
}.sortedWith(compareByDescending<Pair<Long, Media>> { it.first }.thenBy { it.second.key })
    .map { it.second }

private fun QuerySnapshot.tombstones():Map<String,Long> = documents.filter { it.getBoolean("deleted")==true }.associate { it.id to (it.getLong("updatedAtMillis")?:0L) }
private fun QuerySnapshot.toRecentList(excludePending: Boolean = false): List<RecentMediaEntry> = documents.mapNotNull { document ->
    if (excludePending && document.metadata.hasPendingWrites()) return@mapNotNull null
    val media = document.toMedia() ?: return@mapNotNull null
    val timestamp = document.getLong("lastPlayedAtMillis")
        ?: document.getTimestamp("lastPlayedAt")?.toDate()?.time
        ?: 0L
    RecentMediaEntry(media, timestamp)
}.sortedByDescending(RecentMediaEntry::lastPlayedAtMillis)
    .take(AccountMergePolicy.MAX_RECENT)

private fun QuerySnapshot.toPlaybackProgressList(): List<PlaybackProgress> =
    documents.mapNotNull { it.toPlaybackProgress() }.sortedByDescending(PlaybackProgress::updatedAtMillis)

private fun DocumentSnapshot.toPlaybackProgress(): PlaybackProgress? = runCatching {
    if(getBoolean("deleted")==true)return null
    val media = getString("mediaJson")?.let { Media.fromJson(org.json.JSONObject(it)) } ?: return null
    val position = getDouble("positionSeconds") ?: return null
    val duration = getDouble("durationSeconds") ?: return null
    PlaybackProgress(
        key = getString("progressKey") ?: id,
        media = media,
        seasonNumber = getLong("seasonNumber")?.toInt(),
        episodeNumber = getLong("episodeNumber")?.toInt(),
        episodeTitle = getString("episodeTitle"),
        positionSeconds = position,
        durationSeconds = duration,
        updatedAtMillis = getLong("updatedAtMillis") ?: getTimestamp("updatedAt")?.toDate()?.time ?: 0L,
        completed = getBoolean("completed") == true &&
            ((getLong("completionVersion") ?: 0) >= 2 || com.aliflix.app.data.playbackCompleted(position, duration)),
        explicitlyRestarted = getBoolean("explicitlyRestarted") == true,
    ).takeIf { it.key == id && isValidPlaybackProgress(it) }
}.getOrNull()

private fun DocumentSnapshot.toMedia(): Media? {
    if(getBoolean("deleted")==true)return null
    val raw = getString("mediaJson") ?: return null
    val media = runCatching { Media.fromJson(org.json.JSONObject(raw)) }.getOrNull() ?: return null
    return media.takeIf { it.key == id && getString("mediaKey") == it.key }
}

private fun DocumentSnapshot.toSettingsSnapshot(): AccountSettingsSnapshot = AccountSettingsSnapshot(
    generalProvider = getString("generalPlaybackProvider")
        ?: PlaybackProviderId.MOVIEPIRE.name,
    ramoflixUrl = getString("customRamoflixUrl") ?: RamoflixConfig.DEFAULT_URL,
    moviepireUrl = getString("customMoviepireUrl")
        ?: PlaybackProviderId.MOVIEPIRE.defaultBaseUrl,
    dorabyUrl = getString("customDorabyUrl") ?: LEGACY_DORABY_URL,
    askAliflixEnabled = getBoolean("askAliflixEnabled") ?: true,
    recommendationAiModel = getString("recommendationAiModel")
        ?: RecommendationAiModel.GEMINI_4_LIVE.workerValue,
    preferredSubtitleLanguage = getString("preferredSubtitleLanguage") ?: "EN",
    autoDisplaySubtitles = getBoolean("autoDisplaySubtitles") ?: false,
    updatedAtMillis = getLong("updatedAtMillis")
        ?: getTimestamp("updatedAt")?.toDate()?.time
        ?: 0L,
    hasExplicitLocalValues = false,
)
