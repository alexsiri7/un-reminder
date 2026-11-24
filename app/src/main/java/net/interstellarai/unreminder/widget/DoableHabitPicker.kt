package net.interstellarai.unreminder.widget

import kotlinx.coroutines.flow.first
import net.interstellarai.unreminder.data.repository.HabitRepository
import net.interstellarai.unreminder.domain.HabitAvailabilityService
import net.interstellarai.unreminder.domain.HabitOfferResolver
import net.interstellarai.unreminder.domain.model.modeOrSitting
import net.interstellarai.unreminder.service.activity.ActivityRecognitionManager
import net.interstellarai.unreminder.service.notification.EmojiRotator
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the widget shows for its habit: a peeked (not consumed) variant and the sprite tag it
 * carries, or — when the pool is empty — the dedication-level description and no tag, which
 * [net.interstellarai.unreminder.service.notification.SpriteResolver] rotates by habit id.
 */
data class DoableHabit(
    val id: Long,
    val name: String,
    val emoji: String,
    val text: String?,
    val variationId: Long?,
    val spriteTag: String?,
)

/**
 * Chooses what the home-screen widget shows: one habit from the best display tier that has
 * any, so a blocked habit still gets offered. Nothing only when there is no active habit.
 */
@Singleton
class DoableHabitPicker @Inject constructor(
    private val habitRepository: HabitRepository,
    private val availabilityService: HabitAvailabilityService,
    private val habitOfferResolver: HabitOfferResolver,
    private val emojiRotator: EmojiRotator,
    private val activityRecognitionManager: ActivityRecognitionManager,
) {
    suspend fun pick(): DoableHabit? {
        val habits = habitRepository.getAll().first()
        val tiers = availabilityService.computeDisplayTiers(habits)
        val bestTier = tiers.values.minOrNull() ?: return null
        val habit = habits.filter { tiers[it.id] == bestTier }.randomOrNull() ?: return null
        val mode = activityRecognitionManager.resolve().modeOrSitting
        val offer = habitOfferResolver.offerFor(habit, mode)
        // Notifications key the emoji by trigger id; the widget has no trigger, so the
        // habit id keeps each habit's emoji stable across refreshes instead.
        return DoableHabit(
            id = habit.id,
            name = habit.name,
            emoji = emojiRotator.pick(habit.id),
            text = offer.text,
            variationId = offer.variationId,
            spriteTag = offer.spriteTag,
        )
    }
}
