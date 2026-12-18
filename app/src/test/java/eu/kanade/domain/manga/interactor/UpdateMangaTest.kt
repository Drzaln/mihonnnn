package eu.kanade.domain.manga.interactor

import eu.kanade.tachiyomi.data.sync.SyncManager
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository

class UpdateMangaTest {

    private val mangaRepository = mockk<MangaRepository>()
    private val fetchInterval = mockk<FetchInterval>()
    private val syncManager = mockk<SyncManager>(relaxed = true)
    private val updateManga = UpdateManga(mangaRepository, fetchInterval, syncManager)

    @Test
    fun `adding a favorite sets the timestamp and schedules sync`() = runTest {
        val update = slot<MangaUpdate>()
        coEvery { mangaRepository.update(capture(update)) } returns true

        updateManga.awaitUpdateFavorite(1L, favorite = true) shouldBe true

        update.captured.id shouldBe 1L
        update.captured.favoriteAt shouldNotBe null
        verify(exactly = 1) { syncManager.scheduleAutoSync() }
    }

    @Test
    fun `removing a favorite clears the timestamp and schedules sync`() = runTest {
        val update = slot<MangaUpdate>()
        coEvery { mangaRepository.update(capture(update)) } returns true

        updateManga.awaitUpdateFavorite(1L, favorite = false) shouldBe true

        update.captured.id shouldBe 1L
        update.captured.favoriteAt shouldBe null
        verify(exactly = 1) { syncManager.scheduleAutoSync() }
    }

    @Test
    fun `failed favorite update does not schedule sync`() = runTest {
        coEvery { mangaRepository.update(any()) } returns false

        updateManga.awaitUpdateFavorite(1L, favorite = true) shouldBe false

        verify(exactly = 0) { syncManager.scheduleAutoSync() }
    }

    @Test
    fun `bulk favorite update schedules sync once`() = runTest {
        val updates = slot<List<MangaUpdate>>()
        coEvery { mangaRepository.updateAll(capture(updates)) } returns true

        updateManga.awaitUpdateFavorites(listOf(1L, 2L), favorite = false) shouldBe true

        updates.captured.map { it.id } shouldBe listOf(1L, 2L)
        updates.captured.forEach { it.favoriteAt shouldBe null }
        verify(exactly = 1) { syncManager.scheduleAutoSync() }
    }
}
