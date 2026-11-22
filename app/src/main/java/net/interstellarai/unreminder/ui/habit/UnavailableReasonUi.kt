package net.interstellarai.unreminder.ui.habit

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DirectionsWalk
import androidx.compose.material.icons.filled.EventBusy
import androidx.compose.material.icons.filled.LocationOff
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.ui.graphics.vector.ImageVector
import net.interstellarai.unreminder.domain.UnavailableReason

val UnavailableReason.icon: ImageVector
    get() = when (this) {
        UnavailableReason.LOCATION -> Icons.Default.LocationOff
        UnavailableReason.COMPLETED -> Icons.Default.CheckCircle
        UnavailableReason.TIME_WINDOW -> Icons.Outlined.Schedule
        UnavailableReason.ACTIVITY_MODE -> Icons.Default.DirectionsWalk
        UnavailableReason.COOLDOWN -> Icons.Outlined.HourglassEmpty
        UnavailableReason.INACTIVE -> Icons.Default.PauseCircle
        UnavailableReason.DAILY_LIMIT -> Icons.Default.EventBusy
    }

val UnavailableReason.label: String
    get() = when (this) {
        UnavailableReason.INACTIVE -> "inactive"
        UnavailableReason.LOCATION -> "location"
        UnavailableReason.TIME_WINDOW -> "time window"
        UnavailableReason.ACTIVITY_MODE -> "activity"
        UnavailableReason.COMPLETED -> "completed today"
        UnavailableReason.COOLDOWN -> "in cooldown"
        UnavailableReason.DAILY_LIMIT -> "daily limit reached"
    }
