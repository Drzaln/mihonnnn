package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.net.Uri
import android.os.Build
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.model.NewCategory
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.history.model.History
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.history.repository.HistoryRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.sync.service.SyncChangeNotifier
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.time.Instant

/**
 * Zero-server sync. A pack is a full set of user-state values with a timestamp per value, encrypted with a key the
 * user moves between devices themselves. Importing merges by last write, so two packs can be exchanged in any order.
 */
@Inject
@SingleIn(AppScope::class)
class SyncManager(
    private val context: Context,
    private val preferences: SyncPreferences,
    private val json: Json,
    private val mangaRepository: MangaRepository,
    private val chapterRepository: ChapterRepository,
    private val historyRepository: HistoryRepository,
    private val categoryRepository: CategoryRepository,
    private val syncChangeNotifier: SyncChangeNotifier,
    @AppCoroutineScope private val scope: CoroutineScope,
) {

    private val mutex = Mutex()
    private val peerMutex = Mutex()
    private val deferredSyncLock = Any()
    private var scheduledSyncJob: Job? = null
    private var retrySyncJob: Job? = null
    private var retryDelayMillis = INITIAL_RETRY_DELAY_MILLIS

    init {
        syncChangeNotifier.setListener { scheduleAutoSync() }
    }

    fun syncKey(): String? = preferences.syncKey.get().takeIf { it.isNotBlank() }

    fun setSyncKey(key: String) {
        val trimmed = key.trim()
        require(trimmed.length >= MIN_SYNC_KEY_LENGTH) { "Sync key is too short" }
        if (preferences.syncKey.get() != trimmed) {
            stateFile().delete()
        }
        preferences.syncKey.set(trimmed)
    }

    fun createSyncKey(): String {
        val key = SyncCrypto.newKey()
        stateFile().delete()
        preferences.syncKey.set(key)
        return key
    }

    fun suggestedFilename(): String {
        val date = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.ENGLISH).format(Date())
        val suffix = deviceId().take(8)
        return "mihon-sync-$date-$suffix.mhsync"
    }

    suspend fun export(uri: Uri): Int = withContext(Dispatchers.IO) {
        withContext(NonCancellable) {
            val payload = buildPayload()
            context.contentResolver.openOutputStream(uri)
                ?.use { it.write(payload.bytes) }
                ?: error("Could not open the sync file")
            payload.recordCount
        }
    }

    suspend fun import(uri: Uri): Int = withContext(Dispatchers.IO) {
        withContext(NonCancellable) {
            val encrypted = context.contentResolver.openInputStream(uri)
                ?.use { it.readBytes() }
                ?: error("Could not open the sync file")
            require(encrypted.size <= MAX_PACK_BYTES) { "Sync file is too large" }
            mergePayload(encrypted)
        }
    }

    /**
     * Sends this device's pack to the configured peer and merges the reply, so both sides end up with each other's
     * changes in one connection.
     */
    suspend fun syncWithPeer(): Int = withContext(Dispatchers.IO) {
        withContext(NonCancellable) {
            peerMutex.withLock {
                val (host, port) = parsePeerAddress(preferences.peerAddress.get())
                    ?: error("No sync peer configured")
                val local = buildPayload()

                val reply = Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MILLIS)
                    socket.soTimeout = READ_TIMEOUT_MILLIS
                    SyncWire.write(socket, local.bytes)
                    SyncWire.read(socket)
                }
                mergePayload(reply)
            }
        }
    }

    /**
     * Manual sync that clears pending deferred attempts and schedules a retry if the peer is unreachable.
     */
    suspend fun syncNow(): Int {
        clearDeferredSyncs()
        return try {
            val count = syncWithPeer()
            resetRetry()
            count
        } catch (e: IOException) {
            scheduleRetry()
            throw e
        }
    }

    /**
     * Schedules a sync after local edits settle, so a quick series of changes goes out in one exchange.
     */
    fun scheduleAutoSync() {
        if (!canAutoSync()) return
        synchronized(deferredSyncLock) {
            scheduledSyncJob?.cancel()
            retrySyncJob?.cancel()
            retrySyncJob = null
            retryDelayMillis = INITIAL_RETRY_DELAY_MILLIS
            scheduledSyncJob = scope.launch {
                delay(AUTO_SYNC_DEBOUNCE_MILLIS)
                synchronized(deferredSyncLock) {
                    scheduledSyncJob = null
                }
                val _ = attemptAutoSync()
            }
        }
    }

    private fun canAutoSync(): Boolean {
        return preferences.foregroundService.get() &&
            syncKey() != null &&
            preferences.peerAddress.get().isNotBlank()
    }

    /**
     * Best-effort sync when the app comes to the foreground. The foreground service only listens, so the device that
     * opens first starts the exchange.
     */
    suspend fun autoSyncOnLaunch(): Int? {
        clearDeferredSyncs()
        return attemptAutoSync()
    }

    /**
     * Best-effort sync when the app leaves the foreground, before Android may reclaim its process.
     */
    suspend fun autoSyncOnBackground(): Int? {
        clearDeferredSyncs()
        return attemptAutoSync()
    }

    private suspend fun attemptAutoSync(): Int? {
        if (!canAutoSync()) return null
        return try {
            val count = syncWithPeer()
            resetRetry()
            count
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            logcat(LogPriority.DEBUG, e) { "Sync peer unavailable" }
            scheduleRetry()
            null
        } catch (e: Exception) {
            logcat(LogPriority.DEBUG, e) { "Sync failed" }
            null
        }
    }

    private fun scheduleRetry() {
        if (!canAutoSync()) return
        synchronized(deferredSyncLock) {
            if (retrySyncJob != null) return
            val delayMillis = retryDelayMillis
            retryDelayMillis = (retryDelayMillis * 2).coerceAtMost(MAX_RETRY_DELAY_MILLIS)
            retrySyncJob = scope.launch {
                delay(delayMillis)
                synchronized(deferredSyncLock) {
                    retrySyncJob = null
                }
                val _ = attemptAutoSync()
            }
        }
    }

    private fun resetRetry() {
        synchronized(deferredSyncLock) {
            retrySyncJob?.cancel()
            retrySyncJob = null
            retryDelayMillis = INITIAL_RETRY_DELAY_MILLIS
        }
    }

    private fun clearDeferredSyncs() {
        synchronized(deferredSyncLock) {
            scheduledSyncJob?.cancel()
            scheduledSyncJob = null
            retrySyncJob?.cancel()
            retrySyncJob = null
            retryDelayMillis = INITIAL_RETRY_DELAY_MILLIS
        }
    }

    internal suspend fun respondToPeer(request: ByteArray): ByteArray {
        val _ = mergePayload(request)
        return buildPayload().bytes
    }

    internal data class SyncPayload(
        val bytes: ByteArray,
        val recordCount: Int,
    )

    private suspend fun buildPayload(): SyncPayload = withContext(Dispatchers.IO) {
        withContext(NonCancellable) {
            mutex.withLock {
                val key = syncKey() ?: error("No sync key")
                val state = loadState()
                val clock = SyncClock(state.lastTimestamp)
                val snapshot = buildSnapshot(state.records)
                val records = refresh(state, snapshot, clock, deviceId(), stampNewAsOld = false)

                val pack = SyncPack(
                    deviceId = deviceId(),
                    deviceName = Build.MODEL.orEmpty(),
                    exportedAt = System.currentTimeMillis(),
                    records = records,
                    mangas = snapshot.mangaInfos,
                    chapters = snapshot.chapterInfos,
                )
                val bytes = encodePack(pack, key)
                saveState(state.copy(records = records, lastTimestamp = clock.value))
                SyncPayload(bytes, records.count { it.value != null })
            }
        }
    }

    private suspend fun mergePayload(encrypted: ByteArray): Int = withContext(Dispatchers.IO) {
        withContext(NonCancellable) {
            mutex.withLock {
                require(encrypted.size <= MAX_PACK_BYTES) { "Sync payload is too large" }
                val key = syncKey() ?: error("No sync key")
                val pack = decodePack(encrypted, key)
                require(pack.version <= SYNC_PACK_VERSION) { "Sync file is from a newer version" }

                val state = loadState()
                val clock = SyncClock(state.lastTimestamp)
                val snapshot = buildSnapshot(state.records)
                val localRecords = refresh(state, snapshot, clock, deviceId(), stampNewAsOld = true)
                    .associateByTo(LinkedHashMap()) { recordKey(it) }

                val winners = ArrayList<SyncRecord>()
                pack.records.forEach { record ->
                    if (!record.isSupported()) return@forEach
                    clock.observe(record.timestamp)
                    val local = localRecords[recordKey(record)]
                    if (local == null || record.winsOver(local)) {
                        localRecords[recordKey(record)] = record
                        winners += record
                    }
                }

                val mergedState = state.copy(
                    records = localRecords.values.toList(),
                    lastTimestamp = clock.value,
                )
                val applied = syncChangeNotifier.withoutNotifying {
                    applyWinners(winners, pack)
                }
                saveState(mergedState)
                applied
            }
        }
    }

    private fun stateFile(): File = File(context.filesDir, "sync/state.json")

    private fun deviceId(): String {
        val existing = preferences.deviceId.get()
        if (existing.isNotBlank()) return existing
        val id = UUID.randomUUID().toString()
        preferences.deviceId.set(id)
        return id
    }

    private fun loadState(): SyncState {
        val file = stateFile()
        if (!file.isFile) return SyncState()
        return try {
            json.decodeFromString<SyncState>(file.readText())
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Could not read sync state" }
            SyncState()
        }
    }

    private fun saveState(state: SyncState) {
        try {
            val file = stateFile()
            file.parentFile?.mkdirs()
            val temporary = File(file.parentFile, "${file.name}.tmp")
            temporary.writeText(json.encodeToString(state))
            if (!temporary.renameTo(file)) {
                file.writeText(temporary.readText())
                temporary.delete()
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Could not save sync state" }
        }
    }

    private fun encodePack(pack: SyncPack, key: String): ByteArray {
        val payload = json.encodeToString(pack).toByteArray()
        val compressed = ByteArrayOutputStream().use { bytes ->
            GZIPOutputStream(bytes).use { gzip -> gzip.write(payload) }
            bytes.toByteArray()
        }
        return SyncCrypto.encrypt(compressed, key)
    }

    private fun decodePack(encrypted: ByteArray, key: String): SyncPack {
        val compressed = SyncCrypto.decrypt(encrypted, key)
        val payload = GZIPInputStream(ByteArrayInputStream(compressed)).use { it.readBytes() }
        return json.decodeFromString<SyncPack>(payload.decodeToString())
    }

    private fun parsePeerAddress(value: String): Pair<String, Int>? {
        val cleaned = value.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .trimEnd('/')
        if (cleaned.isBlank()) return null

        val separator = cleaned.lastIndexOf(':')
        if (separator > 0 && cleaned.indexOf(':') == separator) {
            val port = cleaned.substring(separator + 1).toIntOrNull()
            if (port != null) return cleaned.substring(0, separator) to port
        }
        return cleaned to SyncWire.DEFAULT_PORT
    }

    private suspend fun buildSnapshot(stateRecords: List<SyncRecord>): Snapshot {
        val values = LinkedHashMap<String, SnapshotValue>()
        val chapterInfos = ArrayList<SyncChapterInfo>()
        fun put(entity: String, key: String, field: String, value: String) {
            val snapshotValue = SnapshotValue(entity, key, field, value)
            values[recordKey(entity, key, field)] = snapshotValue
        }

        val metaKeysByEntity = stateRecords.groupBy { it.entity }
            .mapValues { (_, records) -> records.mapTo(HashSet()) { it.key } }

        val mangas = LinkedHashMap<String, Manga>()
        (mangaRepository.getFavorites() + mangaRepository.getReadMangaNotInLibrary()).forEach { manga ->
            mangas[mangaKey(manga.source, manga.url)] = manga
        }
        metaKeysByEntity[ENTITY_MANGA].orEmpty().forEach { key ->
            if (key in mangas) return@forEach
            val (sourceId, url) = parseMangaKey(key) ?: return@forEach
            mangaRepository.getMangaByUrlAndSourceId(url, sourceId)?.let { mangas[key] = it }
        }

        val categories = categoryRepository.getAll().filter { it.id > 0 }
        categories.forEach { category ->
            put(ENTITY_CATEGORY, category.name, FIELD_CATEGORY_EXISTS, "1")
            put(ENTITY_CATEGORY, category.name, FIELD_CATEGORY_ORDER, category.order.toString())
            put(ENTITY_CATEGORY, category.name, FIELD_CATEGORY_FLAGS, category.flags.toString())
        }

        val mangaIds = mangas.values.map { it.id }
        val mangaKeysById = mangas.entries.associate { (key, manga) -> manga.id to key }
        val chaptersByManga: Map<Long, List<Chapter>> = if (mangaIds.isEmpty()) {
            emptyMap()
        } else {
            chapterRepository.getChaptersByMangaIds(mangaIds)
        }
        val categoriesByManga: Map<Long, List<Category>> = if (mangaIds.isEmpty()) {
            emptyMap()
        } else {
            categoryRepository.getCategoriesByMangaIds(mangaIds)
        }
        val excludedByManga: Map<Long, List<String>> = if (mangaIds.isEmpty()) {
            emptyMap()
        } else {
            mangaRepository.getExcludedScanlatorsByMangaIds(mangaIds)
        }
        val historiesByManga: Map<Long, List<History>> = if (mangaIds.isEmpty()) {
            emptyMap()
        } else {
            historyRepository.getHistoryByMangaIds(mangaIds)
        }

        val chapterIdToKey = HashMap<Long, String>()
        val chaptersByKey = LinkedHashMap<String, Chapter>()
        chaptersByManga.forEach { (mangaId, chapters) ->
            val mangaKeyValue = mangaKeysById[mangaId] ?: return@forEach
            chapters.forEach { chapter ->
                val key = chapterKey(mangaKeyValue, chapter.url)
                chapterIdToKey[chapter.id] = key
                chaptersByKey[key] = chapter
            }
        }

        val historyChapterKeys = historiesByManga.values
            .flatten()
            .mapNotNull { chapterIdToKey[it.chapterId] }
            .toHashSet()

        chaptersByKey.forEach { (key, chapter) ->
            val hasState = chapter.read || chapter.bookmark || chapter.lastPageRead > 0
            val hasMetadata = key in metaKeysByEntity[ENTITY_CHAPTER].orEmpty() ||
                key in metaKeysByEntity[ENTITY_HISTORY].orEmpty()
            if (!hasState && !hasMetadata && key !in historyChapterKeys) return@forEach

            if (chapter.read) put(ENTITY_CHAPTER, key, FIELD_CHAPTER_READ, "1")
            if (chapter.bookmark) put(ENTITY_CHAPTER, key, FIELD_CHAPTER_BOOKMARK, "1")
            if (chapter.lastPageRead > 0) {
                put(ENTITY_CHAPTER, key, FIELD_CHAPTER_LAST_PAGE, chapter.lastPageRead.toString())
            }

            val mangaKeyValue = mangaKeysById[chapter.mangaId] ?: return@forEach
            val (mangaSourceId, mangaUrl) = parseMangaKey(mangaKeyValue) ?: return@forEach
            chapterInfos += SyncChapterInfo(
                mangaSourceId = mangaSourceId,
                mangaUrl = mangaUrl,
                url = chapter.url,
                name = chapter.name,
                chapterNumber = chapter.chapterNumber,
                scanlator = chapter.scanlator,
                sourceOrder = chapter.sourceOrder,
            )
        }

        historiesByManga.forEach { (mangaId, histories) ->
            val mangaKeyValue = mangaKeysById[mangaId] ?: return@forEach
            histories.forEach { history ->
                val chapterKeyValue = chapterIdToKey[history.chapterId] ?: return@forEach
                history.readAt?.let { readAt ->
                    put(ENTITY_HISTORY, chapterKeyValue, FIELD_HISTORY_READ_AT, readAt.toEpochMilliseconds().toString())
                }
            }
        }

        categoriesByManga.forEach { (mangaId, mangaCategories) ->
            val mangaKeyValue = mangaKeysById[mangaId] ?: return@forEach
            mangaCategories.filter { it.name.isNotEmpty() }.forEach { category ->
                put(
                    ENTITY_MANGA_CATEGORY,
                    "$mangaKeyValue$SYNC_SEPARATOR${category.name}",
                    FIELD_PRESENT,
                    "1",
                )
            }
        }

        excludedByManga.forEach { (mangaId, scanlators) ->
            val mangaKeyValue = mangaKeysById[mangaId] ?: return@forEach
            scanlators.forEach { scanlator ->
                put(
                    ENTITY_EXCLUDED_SCANLATOR,
                    "$mangaKeyValue$SYNC_SEPARATOR$scanlator",
                    FIELD_PRESENT,
                    "1",
                )
            }
        }

        mangas.forEach { (_, manga) ->
            val key = mangaKey(manga.source, manga.url)
            val favoriteAt = manga.favoriteAt
            if (favoriteAt != null) {
                put(ENTITY_MANGA, key, FIELD_MANGA_FAVORITE, favoriteAt.toEpochMilliseconds().toString())
            }
            if (manga.notes.isNotEmpty()) put(ENTITY_MANGA, key, FIELD_MANGA_NOTES, manga.notes)
            if (manga.viewerFlags != 0L) {
                put(ENTITY_MANGA, key, FIELD_MANGA_READER_FLAGS, manga.viewerFlags.toString())
            }
            if (manga.chapterFlags != 0L) {
                put(ENTITY_MANGA, key, FIELD_MANGA_CHAPTER_FLAGS, manga.chapterFlags.toString())
            }
        }

        return Snapshot(
            values = values,
            mangaInfos = mangas.values.map {
                SyncMangaInfo(
                    sourceId = it.source,
                    url = it.url,
                    title = it.title,
                    thumbnailUrl = it.thumbnailUrl,
                )
            },
            chapterInfos = chapterInfos,
            knownMangaKeys = mangas.keys,
            knownChapterKeys = chaptersByKey.keys,
        )
    }

    private fun refresh(
        state: SyncState,
        snapshot: Snapshot,
        clock: SyncClock,
        deviceId: String,
        stampNewAsOld: Boolean,
    ): List<SyncRecord> {
        val records = state.records.associateByTo(LinkedHashMap()) { recordKey(it) }

        snapshot.values.forEach { (key, value) ->
            val existing = records[key]
            if (existing == null || existing.value != value.value) {
                records[key] = SyncRecord(
                    entity = value.entity,
                    key = value.key,
                    field = value.field,
                    value = value.value,
                    // A value that was never synced is adopted rather than overwriting the pack being imported. Its
                    // real change time is unknown, so the pack's value wins when both describe the same entity.
                    timestamp = if (existing == null && stampNewAsOld) 0L else clock.next(),
                    deviceId = deviceId,
                )
            }
        }

        records.values.toList().forEach { existing ->
            val key = recordKey(existing)
            if (key in snapshot.values || existing.value == null) return@forEach
            if (!shouldTombstone(existing, snapshot)) return@forEach
            records[key] = existing.copy(value = null, timestamp = clock.next(), deviceId = deviceId)
        }

        return records.values.toList()
    }

    private fun shouldTombstone(record: SyncRecord, snapshot: Snapshot): Boolean {
        return when (record.entity) {
            ENTITY_MANGA -> record.key in snapshot.knownMangaKeys
            ENTITY_CHAPTER -> record.key in snapshot.knownChapterKeys
            ENTITY_HISTORY -> record.key in snapshot.knownChapterKeys
            ENTITY_CATEGORY -> true
            ENTITY_MANGA_CATEGORY, ENTITY_EXCLUDED_SCANLATOR ->
                mangaKeyOfEntityKey(record.key) in snapshot.knownMangaKeys
            else -> false
        }
    }

    private suspend fun applyWinners(winners: List<SyncRecord>, pack: SyncPack): Int {
        if (winners.isEmpty()) return 0

        applyCategories(winners)

        val mangaInfoByKey = pack.mangas.associateBy { mangaKey(it.sourceId, it.url) }
        val mangaCache = HashMap<String, Manga?>()

        suspend fun findManga(key: String): Manga? {
            if (mangaCache.containsKey(key)) return mangaCache[key]
            val (sourceId, url) = parseMangaKey(key) ?: return null
            val manga = mangaRepository.getMangaByUrlAndSourceId(url, sourceId)
            mangaCache[key] = manga
            return manga
        }

        suspend fun ensureManga(key: String): Manga? {
            findManga(key)?.let { return it }
            val info = mangaInfoByKey[key] ?: return null
            val _ = mangaRepository.insertNetworkManga(
                listOf(
                    Manga.create().copy(
                        source = info.sourceId,
                        url = info.url,
                        title = info.title,
                        thumbnailUrl = info.thumbnailUrl,
                    ),
                ),
            )
            mangaCache.remove(key)
            return findManga(key)
        }

        val neededMangaKeys = winners.mapNotNull { record ->
            when (record.entity) {
                ENTITY_MANGA -> record.key.takeIf { record.value != null }
                ENTITY_CHAPTER, ENTITY_HISTORY, ENTITY_MANGA_CATEGORY, ENTITY_EXCLUDED_SCANLATOR ->
                    mangaKeyOfEntityKey(record.key).takeIf { record.value != null }
                else -> null
            }
        }.toSet()
        neededMangaKeys.forEach { val _ = ensureManga(it) }

        applyMangaFields(winners) { key -> findManga(key) }
        applyMangaCategories(winners) { key -> findManga(key) }
        applyExcludedScanlators(winners) { key -> findManga(key) }

        val chapterInfoByKey = pack.chapters.associateBy {
            chapterKey(mangaKey(it.mangaSourceId, it.mangaUrl), it.url)
        }
        val chapterCache = HashMap<String, Chapter?>()

        suspend fun findChapter(key: String): Chapter? {
            if (chapterCache.containsKey(key)) return chapterCache[key]
            val (chapterMangaKey, chapterUrl) = parseChapterKey(key) ?: return null
            val chapter = findManga(chapterMangaKey)?.let { manga ->
                chapterRepository.getChapterByUrlAndMangaId(chapterUrl, manga.id)
            }
            chapterCache[key] = chapter
            return chapter
        }

        val missingByManga = HashMap<String, MutableList<SyncChapterInfo>>()
        winners.filter { it.entity == ENTITY_CHAPTER || it.entity == ENTITY_HISTORY }
            .filter { it.value != null }
            .map { it.key }
            .distinct()
            .forEach { key ->
                if (findChapter(key) != null) return@forEach
                val info = chapterInfoByKey[key] ?: return@forEach
                missingByManga.getOrPut(mangaKey(info.mangaSourceId, info.mangaUrl)) { ArrayList() }.add(info)
            }
        missingByManga.forEach { (key, infos) ->
            val manga = ensureManga(key) ?: return@forEach
            val stubs = infos.map { info ->
                Chapter.create().copy(
                    mangaId = manga.id,
                    url = info.url,
                    name = info.name,
                    number = info.chapterNumber.takeIf { it >= 0 }?.toString() ?: Chapter.NAN,
                    scanlators = listOfNotNull(info.scanlator),
                    sourceOrder = info.sourceOrder,
                )
            }
            val _ = chapterRepository.updateFromRemote(emptyList(), stubs, emptyList())
            infos.forEach { chapterCache.remove(chapterKey(key, it.url)) }
        }

        applyChapterFields(winners) { key -> findChapter(key) }
        applyHistory(winners) { key -> findChapter(key) }
        return winners.size
    }

    private suspend fun applyCategories(winners: List<SyncRecord>) {
        val byCategory = winners.filter { it.entity == ENTITY_CATEGORY }.groupBy { it.key }
        byCategory.forEach { (name, records) ->
            if (name.isBlank()) return@forEach
            val exists = records.firstOrNull { it.field == FIELD_CATEGORY_EXISTS } ?: return@forEach
            if (exists.value == null) {
                categoryRepository.getAll()
                    .firstOrNull { it.name == name && it.id > 0 }
                    ?.let { categoryRepository.delete(it.id) }
            } else {
                val current = categoryRepository.getAll().firstOrNull { it.name == name }
                if (current == null) {
                    val flags = records.firstOrNull { it.field == FIELD_CATEGORY_FLAGS }
                        ?.value
                        ?.toLongOrNull()
                        ?: 0L
                    categoryRepository.insert(NewCategory(name, flags))
                }
            }
        }

        val flagsByName = winners
            .filter { it.entity == ENTITY_CATEGORY && it.field == FIELD_CATEGORY_FLAGS && it.value != null }
            .associate { it.key to it.value!! }
        val orderByName = winners
            .filter { it.entity == ENTITY_CATEGORY && it.field == FIELD_CATEGORY_ORDER && it.value != null }
            .associate { it.key to it.value!!.toLongOrNull() }

        val categories = categoryRepository.getAll().filter { it.id > 0 }
        categories.forEach { category ->
            flagsByName[category.name]?.toLongOrNull()?.let { categoryRepository.updateFlags(category.id, it) }
        }

        val ordered = categories.sortedWith(
            compareBy<Category> { orderByName[it.name] ?: it.order }.thenBy { it.order },
        )
        categoryRepository.updateAllOrders(ordered.map { it.id })
    }

    private suspend fun applyMangaFields(
        winners: List<SyncRecord>,
        findManga: suspend (String) -> Manga?,
    ) {
        winners.filter { it.entity == ENTITY_MANGA }.groupBy { it.key }.forEach { (key, records) ->
            val manga = findManga(key) ?: return@forEach
            val update = MangaUpdate(manga.id) {
                records.firstOrNull { it.field == FIELD_MANGA_FAVORITE }?.let { record ->
                    favoriteAt = record.value?.toLongOrNull()?.let { Instant.fromEpochMilliseconds(it) }
                }
                records.firstOrNull { it.field == FIELD_MANGA_NOTES }?.let { record ->
                    notes = record.value ?: ""
                }
                records.firstOrNull { it.field == FIELD_MANGA_READER_FLAGS }?.let { record ->
                    viewerFlags = record.value?.toLongOrNull() ?: 0L
                }
                records.firstOrNull { it.field == FIELD_MANGA_CHAPTER_FLAGS }?.let { record ->
                    chapterFlags = record.value?.toLongOrNull() ?: 0L
                }
            }
            check(mangaRepository.update(update)) { "Could not update manga" }
        }
    }

    private suspend fun applyMangaCategories(
        winners: List<SyncRecord>,
        findManga: suspend (String) -> Manga?,
    ) {
        val byManga = winners.filter { it.entity == ENTITY_MANGA_CATEGORY }
            .groupBy { mangaKeyOfEntityKey(it.key) }
        if (byManga.isEmpty()) return

        val categoryIds = categoryRepository.getAll()
            .filter { it.id > 0 }
            .associate { it.name to it.id }

        byManga.forEach { (mangaKeyValue, records) ->
            val manga = findManga(mangaKeyValue) ?: return@forEach
            val desired = categoryRepository.getCategoriesByMangaId(manga.id)
                .mapTo(HashSet()) { it.name }
            records.forEach { record ->
                val categoryName = record.key.substringAfterLast(SYNC_SEPARATOR)
                if (record.value != null) {
                    desired += categoryName
                } else {
                    desired -= categoryName
                }
            }
            mangaRepository.setMangaCategories(
                manga.id,
                desired.mapNotNull { categoryIds[it] },
            )
        }
    }

    private suspend fun applyExcludedScanlators(
        winners: List<SyncRecord>,
        findManga: suspend (String) -> Manga?,
    ) {
        val byManga = winners.filter { it.entity == ENTITY_EXCLUDED_SCANLATOR }
            .groupBy { mangaKeyOfEntityKey(it.key) }
        if (byManga.isEmpty()) return

        byManga.forEach { (mangaKeyValue, records) ->
            val manga = findManga(mangaKeyValue) ?: return@forEach
            val desired = mangaRepository.getExcludedScanlators(manga.id).toMutableSet()
            records.forEach { record ->
                val scanlator = record.key.substringAfterLast(SYNC_SEPARATOR)
                if (record.value != null) {
                    desired += scanlator
                } else {
                    desired -= scanlator
                }
            }
            mangaRepository.setExcludedScanlators(manga.id, desired)
        }
    }

    private suspend fun applyChapterFields(
        winners: List<SyncRecord>,
        findChapter: suspend (String) -> Chapter?,
    ) {
        winners.filter { it.entity == ENTITY_CHAPTER }.groupBy { it.key }.forEach { (key, records) ->
            val chapter = findChapter(key) ?: return@forEach
            val update = ChapterUpdate(chapter.id) {
                records.firstOrNull { it.field == FIELD_CHAPTER_READ }?.let { record ->
                    read = record.value == "1"
                }
                records.firstOrNull { it.field == FIELD_CHAPTER_BOOKMARK }?.let { record ->
                    bookmark = record.value == "1"
                }
                records.firstOrNull { it.field == FIELD_CHAPTER_LAST_PAGE }?.let { record ->
                    lastPageRead = record.value?.toIntOrNull() ?: 0
                }
            }
            chapterRepository.update(update)
        }
    }

    private suspend fun applyHistory(
        winners: List<SyncRecord>,
        findChapter: suspend (String) -> Chapter?,
    ) {
        val records = winners.filter { it.entity == ENTITY_HISTORY }
        if (records.isEmpty()) return

        val chapterIds = records.mapNotNull { findChapter(it.key)?.id }.distinct()
        val histories = if (chapterIds.isEmpty()) {
            emptyMap()
        } else {
            historyRepository.getHistoryByMangaIds(
                records.mapNotNull { findChapter(it.key)?.mangaId }.distinct(),
            )
        }
        val historyByChapterId = histories.values.flatten().associateBy { it.chapterId }

        var resetAnything = false
        records.forEach { record ->
            val chapter = findChapter(record.key) ?: return@forEach
            if (record.value == null) {
                historyByChapterId[chapter.id]?.let {
                    historyRepository.resetHistory(it.id)
                    resetAnything = true
                }
            } else {
                val readAt = record.value.toLongOrNull() ?: return@forEach
                historyRepository.upsertHistory(
                    HistoryUpdate(
                        chapterId = chapter.id,
                        readAt = Instant.fromEpochMilliseconds(readAt),
                        sessionReadDuration = 0,
                    ),
                )
            }
        }
        if (resetAnything) historyRepository.deleteResetHistory()
    }

    private fun SyncRecord.winsOver(other: SyncRecord): Boolean {
        if (entity == ENTITY_HISTORY && field == FIELD_HISTORY_READ_AT && value != null && other.value != null) {
            val readAt = value.toLongOrNull()
            val otherReadAt = other.value.toLongOrNull()
            if (readAt != null && otherReadAt != null) {
                return readAt > otherReadAt ||
                    (readAt == otherReadAt && deviceId > other.deviceId)
            }
        }
        return timestamp > other.timestamp ||
            (timestamp == other.timestamp && deviceId > other.deviceId)
    }

    private fun SyncRecord.isSupported(): Boolean {
        return when (entity) {
            ENTITY_MANGA -> field in setOf(
                FIELD_MANGA_FAVORITE,
                FIELD_MANGA_NOTES,
                FIELD_MANGA_READER_FLAGS,
                FIELD_MANGA_CHAPTER_FLAGS,
            )
            ENTITY_CHAPTER -> field in setOf(
                FIELD_CHAPTER_READ,
                FIELD_CHAPTER_BOOKMARK,
                FIELD_CHAPTER_LAST_PAGE,
            )
            ENTITY_HISTORY -> field == FIELD_HISTORY_READ_AT
            ENTITY_CATEGORY -> field in setOf(
                FIELD_CATEGORY_EXISTS,
                FIELD_CATEGORY_ORDER,
                FIELD_CATEGORY_FLAGS,
            )
            ENTITY_MANGA_CATEGORY, ENTITY_EXCLUDED_SCANLATOR -> field == FIELD_PRESENT
            else -> false
        }
    }

    private fun parseMangaKey(key: String): Pair<Long, String>? {
        val separator = key.indexOf(SYNC_SEPARATOR)
        if (separator <= 0 || separator == key.lastIndex) return null
        val sourceId = key.substring(0, separator).toLongOrNull() ?: return null
        return sourceId to key.substring(separator + 1)
    }

    private fun parseChapterKey(key: String): Pair<String, String>? {
        val lastSeparator = key.lastIndexOf(SYNC_SEPARATOR)
        if (lastSeparator <= 0 || lastSeparator == key.lastIndex) return null
        return key.substring(0, lastSeparator) to key.substring(lastSeparator + 1)
    }

    private data class SnapshotValue(
        val entity: String,
        val key: String,
        val field: String,
        val value: String,
    )

    private class Snapshot(
        val values: Map<String, SnapshotValue>,
        val mangaInfos: List<SyncMangaInfo>,
        val chapterInfos: List<SyncChapterInfo>,
        val knownMangaKeys: Set<String>,
        val knownChapterKeys: Set<String>,
    )

    private class SyncClock(var value: Long = 0L) {
        fun next(): Long {
            val now = System.currentTimeMillis() shl 20
            value = if (now > value) now else value + 1
            return value
        }

        fun observe(timestamp: Long) {
            if (timestamp > value) value = timestamp
        }
    }

    companion object {
        private const val MAX_PACK_BYTES = 64 * 1024 * 1024
        private const val CONNECT_TIMEOUT_MILLIS = 5_000
        private const val READ_TIMEOUT_MILLIS = 30_000
        private const val AUTO_SYNC_DEBOUNCE_MILLIS = 1_000L
        private const val INITIAL_RETRY_DELAY_MILLIS = 2_000L
        private const val MAX_RETRY_DELAY_MILLIS = 60_000L

        const val MIN_SYNC_KEY_LENGTH = 16

        private const val ENTITY_MANGA = "manga"
        private const val ENTITY_CHAPTER = "chapter"
        private const val ENTITY_HISTORY = "history"
        private const val ENTITY_CATEGORY = "category"
        private const val ENTITY_MANGA_CATEGORY = "manga_category"
        private const val ENTITY_EXCLUDED_SCANLATOR = "excluded_scanlator"

        private const val FIELD_MANGA_FAVORITE = "favorite"
        private const val FIELD_MANGA_NOTES = "notes"
        private const val FIELD_MANGA_READER_FLAGS = "reader_flags"
        private const val FIELD_MANGA_CHAPTER_FLAGS = "chapter_flags"
        private const val FIELD_CHAPTER_READ = "read"
        private const val FIELD_CHAPTER_BOOKMARK = "bookmark"
        private const val FIELD_CHAPTER_LAST_PAGE = "last_page_read"
        private const val FIELD_HISTORY_READ_AT = "read_at"
        private const val FIELD_CATEGORY_EXISTS = "exists"
        private const val FIELD_CATEGORY_ORDER = "order"
        private const val FIELD_CATEGORY_FLAGS = "flags"
        private const val FIELD_PRESENT = "present"
    }
}
