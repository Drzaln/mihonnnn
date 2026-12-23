package eu.kanade.domain.manga.interactor

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository

class UpdateMangaTest {

    private val mangaRepository = mockk<MangaRepository>()
    private val fetchInterval = mockk<FetchInterval>()
    private val updateManga = UpdateManga(mangaRepository, fetchInterval)

    @Test
    fun `adding a favorite sets the timestamp`() = runTest {
        val update = slot<MangaUpdate>()
        coEvery { mangaRepository.update(capture(update)) } returns true

        updateManga.awaitUpdateFavorite(1L, favorite = true) shouldBe true

        update.captured.id shouldBe 1L
        update.captured.favoriteAt shouldNotBe null
    }

    @Test
    fun `removing a favorite clears the timestamp`() = runTest {
        val update = slot<MangaUpdate>()
        coEvery { mangaRepository.update(capture(update)) } returns true

        updateManga.awaitUpdateFavorite(1L, favorite = false) shouldBe true

        update.captured.id shouldBe 1L
        update.captured.favoriteAt shouldBe null
    }

    @Test
    fun `empty bulk favorite update writes nothing`() = runTest {
        updateManga.awaitUpdateFavorites(emptyList(), favorite = false) shouldBe true

        coVerify(exactly = 0) { mangaRepository.updateAll(any()) }
    }

    @Test
    fun `bulk favorite update clears every timestamp`() = runTest {
        val updates = slot<List<MangaUpdate>>()
        coEvery { mangaRepository.updateAll(capture(updates)) } returns true

        updateManga.awaitUpdateFavorites(listOf(1L, 2L), favorite = false) shouldBe true

        updates.captured.map { it.id } shouldBe listOf(1L, 2L)
        updates.captured.forEach { it.favoriteAt shouldBe null }
    }
}
