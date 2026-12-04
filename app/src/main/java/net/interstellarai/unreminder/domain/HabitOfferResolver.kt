package net.interstellarai.unreminder.domain

import net.interstellarai.unreminder.data.db.HabitEntity
import net.interstellarai.unreminder.data.repository.HabitLevelDescriptionRepository
import net.interstellarai.unreminder.data.repository.VariationRepository
import net.interstellarai.unreminder.domain.model.ActivityMode
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a pull surface shows for a habit: a peeked (not consumed) variant and the sprite tag it
 * carries, or — when the pool is empty — the dedication-level description and no tag.
 */
data class HabitOffer(val text: String?, val variationId: Long?, val spriteTag: String?)

/**
 * Chooses what to offer for a habit on the Now menu and the widget: the next unused variant
 * for the given mode, falling back to the habit's dedication-level description when its pool
 * is empty. A blank description reads as no text rather than an empty row.
 */
@Singleton
class HabitOfferResolver @Inject constructor(
    private val variationRepository: VariationRepository,
    private val levelDescriptionRepository: HabitLevelDescriptionRepository,
) {
    suspend fun offerFor(habit: HabitEntity, mode: ActivityMode): HabitOffer {
        val variation = variationRepository.peekUnusedVariation(habit.id, mode)
        val text = variation?.text
            ?: levelDescriptionRepository.getDescriptionForLevel(habit.id, habit.dedicationLevel)
        return HabitOffer(
            text = text?.takeIf { it.isNotBlank() },
            variationId = variation?.id,
            spriteTag = variation?.spriteTag,
        )
    }
}
