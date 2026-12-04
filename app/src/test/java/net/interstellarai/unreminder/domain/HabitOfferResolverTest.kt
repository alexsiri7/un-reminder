package net.interstellarai.unreminder.domain

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import net.interstellarai.unreminder.data.db.HabitEntity
import net.interstellarai.unreminder.data.db.VariationEntity
import net.interstellarai.unreminder.data.repository.HabitLevelDescriptionRepository
import net.interstellarai.unreminder.data.repository.VariationRepository
import net.interstellarai.unreminder.domain.model.ActivityMode
import net.interstellarai.unreminder.domain.model.VariantShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

class HabitOfferResolverTest {

    private val variationRepository: VariationRepository = mockk()
    private val levelDescriptionRepository: HabitLevelDescriptionRepository = mockk()
    private val resolver = HabitOfferResolver(variationRepository, levelDescriptionRepository)

    private fun habit(id: Long = 1L, level: Int = 2) = HabitEntity(id = id, name = "habit $id", dedicationLevel = level)

    private fun variation(id: Long, habitId: Long, text: String = "variant $id", spriteTag: String? = null) =
        VariationEntity(
            id = id, habitId = habitId, text = text, promptFingerprint = "fp",
            generatedAt = Instant.EPOCH, shape = VariantShape.STATEMENT, spriteTag = spriteTag,
        )

    @Test
    fun `offers the peeked variant's text, id and sprite tag when the pool has one`() = runTest {
        val h = habit(level = 4)
        coEvery { variationRepository.peekUnusedVariation(1L, ActivityMode.SITTING) } returns
            variation(7L, 1L, "sit like a wizard", "wizard")

        val offer = resolver.offerFor(h, ActivityMode.SITTING)

        assertEquals(HabitOffer(text = "sit like a wizard", variationId = 7L, spriteTag = "wizard"), offer)
    }

    @Test
    fun `an empty pool falls back to the level description with no variant or tag`() = runTest {
        val h = habit(level = 4)
        coEvery { variationRepository.peekUnusedVariation(1L, ActivityMode.SITTING) } returns null
        coEvery { levelDescriptionRepository.getDescriptionForLevel(1L, 4) } returns "ten minutes"

        val offer = resolver.offerFor(h, ActivityMode.SITTING)

        assertEquals(HabitOffer(text = "ten minutes", variationId = null, spriteTag = null), offer)
    }

    @Test
    fun `a blank level description leaves the text null rather than blank`() = runTest {
        val h = habit(level = 2)
        coEvery { variationRepository.peekUnusedVariation(1L, ActivityMode.SITTING) } returns null
        coEvery { levelDescriptionRepository.getDescriptionForLevel(1L, 2) } returns " "

        val offer = resolver.offerFor(h, ActivityMode.SITTING)

        assertNull(offer.text)
    }

    @Test
    fun `peeks for the given mode and never consumes`() = runTest {
        val h = habit()
        coEvery { variationRepository.peekUnusedVariation(1L, ActivityMode.TRANSPORT) } returns variation(9L, 1L)

        val offer = resolver.offerFor(h, ActivityMode.TRANSPORT)

        assertEquals(9L, offer.variationId)
    }
}
