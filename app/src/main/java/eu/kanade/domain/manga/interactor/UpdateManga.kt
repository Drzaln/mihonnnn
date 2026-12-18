package eu.kanade.domain.manga.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.sync.SyncManager
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import kotlin.time.Clock
import kotlin.time.Instant

@Inject
class UpdateManga(
    private val mangaRepository: MangaRepository,
    private val fetchInterval: FetchInterval,
    private val syncManager: SyncManager,
) {

    @IgnorableReturnValue
    suspend fun await(mangaUpdate: MangaUpdate): Boolean {
        return mangaRepository.update(mangaUpdate)
    }

    @IgnorableReturnValue
    suspend fun awaitAll(mangaUpdates: List<MangaUpdate>): Boolean {
        return mangaRepository.updateAll(mangaUpdates)
    }

    @IgnorableReturnValue
    suspend fun awaitUpdateFetchInterval(
        manga: Manga,
        timeZone: TimeZone = TimeZone.currentSystemDefault(),
        dateTime: LocalDateTime = Clock.System.now().toLocalDateTime(timeZone),
        window: ClosedRange<Instant>? = fetchInterval.getWindow(dateTime.date, timeZone),
    ): Boolean {
        return mangaRepository.update(
            fetchInterval.withFetchInterval(manga, dateTime, timeZone, window),
        )
    }

    /**
     * Updates the fetch interval and marks the chapter list as changed in a single write.
     */
    @IgnorableReturnValue
    suspend fun awaitUpdateFetchIntervalAndLastUpdate(
        manga: Manga,
        timeZone: TimeZone,
        dateTime: LocalDateTime,
        window: ClosedRange<Instant>?,
        foundRelease: Boolean,
    ): Boolean {
        return mangaRepository.update(
            fetchInterval.withFetchInterval(manga, dateTime, timeZone, window, foundRelease).apply {
                lastUpdate = Clock.System.now()
            },
        )
    }

    @IgnorableReturnValue
    suspend fun awaitUpdateCoverLastModified(mangaId: Long): Boolean {
        return mangaRepository.update(
            MangaUpdate(mangaId) {
                coverLastModified = Clock.System.now()
            },
        )
    }

    @IgnorableReturnValue
    suspend fun awaitUpdateFavorite(mangaId: Long, favorite: Boolean): Boolean {
        return updateFavorite(listOf(mangaId), favorite)
    }

    @IgnorableReturnValue
    suspend fun awaitUpdateFavorites(mangaIds: List<Long>, favorite: Boolean): Boolean {
        return updateFavorite(mangaIds, favorite)
    }

    private suspend fun updateFavorite(mangaIds: List<Long>, favorite: Boolean): Boolean {
        if (mangaIds.isEmpty()) return true
        val newFavoriteAt = if (favorite) Clock.System.now() else null
        val updates = mangaIds.map { mangaId ->
            MangaUpdate(mangaId) { favoriteAt = newFavoriteAt }
        }
        val updated = if (updates.size == 1) {
            mangaRepository.update(updates.single())
        } else {
            mangaRepository.updateAll(updates)
        }
        if (updated) syncManager.scheduleAutoSync()
        return updated
    }
}
