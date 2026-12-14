package net.interstellarai.unreminder.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import net.interstellarai.unreminder.domain.model.ActivityMode
import net.interstellarai.unreminder.domain.model.NotificationStyle
import net.interstellarai.unreminder.domain.model.TriggerStatus
import java.time.Instant

@Entity(tableName = "triggers")
data class TriggerEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    @ColumnInfo(name = "window_id")
    val windowId: Long? = null,
    @ColumnInfo(name = "habit_id")
    val habitId: Long? = null,
    @ColumnInfo(name = "scheduled_at")
    val scheduledAt: Instant,
    @ColumnInfo(name = "fired_at")
    val firedAt: Instant? = null,
    val status: TriggerStatus = TriggerStatus.SCHEDULED,
    @ColumnInfo(name = "generated_prompt")
    val generatedPrompt: String? = null,
    /** The variant's action_url as delivered, frozen like generated_prompt so the detail screen shows what the notification carried. */
    @ColumnInfo(name = "action_url")
    val actionUrl: String? = null,
    /** The look the notification was posted with, frozen like action_url so a style can be read against its outcome. Null on rows fired before styles existed. */
    @ColumnInfo(name = "style")
    val style: NotificationStyle? = null,
    /** The sprite tag the notification was posted with, frozen like action_url so the detail screen shows the same mascot. Null on rows fired before it was recorded. */
    @ColumnInfo(name = "sprite_tag")
    val spriteTag: String? = null,
    /**
     * The variation that fired, so every surface can derive the same look from it
     * (VariantTreatment). An id, not a foreign key: the row may be pruned on refill. Null on a
     * level-description fallback and on rows fired before it was recorded.
     */
    @ColumnInfo(name = "variation_id")
    val variationId: Long? = null,
    @ColumnInfo(name = "source")
    val source: String? = null,
    /** The activity mode resolved when it fired. Null on rows fired before it was recorded and on rows never fired. */
    @ColumnInfo(name = "activity_mode")
    val activityMode: ActivityMode? = null,
    /** The habit's dedication level when it fired. Null on rows fired before it was recorded. */
    @ColumnInfo(name = "dedication_level")
    val dedicationLevel: Int? = null,
    /**
     * The saved place the user was at when it fired. An id, not a foreign key: the location may
     * be deleted. Null away from every saved place and on rows fired before it was recorded.
     */
    @ColumnInfo(name = "location_id")
    val locationId: Long? = null,
    /** When the current outcome was recorded. Null while unanswered and on rows answered before it was recorded. */
    @ColumnInfo(name = "outcome_at")
    val outcomeAt: Instant? = null,
)
