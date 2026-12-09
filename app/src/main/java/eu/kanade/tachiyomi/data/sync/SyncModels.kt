package eu.kanade.tachiyomi.data.sync

import kotlinx.serialization.Serializable

/**
 * Separates the parts of an entity key. URLs can contain most printable characters, so the control character keeps
 * the parts unambiguous.
 */
internal const val SYNC_SEPARATOR = "\u001F"

internal const val SYNC_PACK_VERSION = 1

@Serializable
internal data class SyncPack(
    val version: Int = SYNC_PACK_VERSION,
    val deviceId: String,
    val deviceName: String,
    val exportedAt: Long,
    val records: List<SyncRecord>,
    val mangas: List<SyncMangaInfo> = emptyList(),
    val chapters: List<SyncChapterInfo> = emptyList(),
)

/**
 * One user-state value and the moment it changed. A null [value] is a tombstone.
 */
@Serializable
internal data class SyncRecord(
    val entity: String,
    val key: String,
    val field: String,
    val value: String? = null,
    val timestamp: Long,
    val deviceId: String,
)

@Serializable
internal data class SyncState(
    val lastTimestamp: Long = 0L,
    val records: List<SyncRecord> = emptyList(),
)

@Serializable
internal data class SyncMangaInfo(
    val sourceId: Long,
    val url: String,
    val title: String,
    val thumbnailUrl: String? = null,
)

@Serializable
internal data class SyncChapterInfo(
    val mangaSourceId: Long,
    val mangaUrl: String,
    val url: String,
    val name: String,
    val chapterNumber: Double,
    val scanlator: String? = null,
    val sourceOrder: Long = 0L,
)

internal fun mangaKey(sourceId: Long, url: String): String = "$sourceId$SYNC_SEPARATOR$url"

internal fun chapterKey(mangaKey: String, url: String): String = "$mangaKey$SYNC_SEPARATOR$url"

internal fun recordKey(record: SyncRecord): String = recordKey(record.entity, record.key, record.field)

internal fun recordKey(entity: String, key: String, field: String): String =
    "$entity$SYNC_SEPARATOR$key$SYNC_SEPARATOR$field"

internal fun mangaKeyOfEntityKey(key: String): String = key.substringBeforeLast(SYNC_SEPARATOR)
