package net.interstellarai.unreminder.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp

// ─────────────────────────────────────────────────────────────────────────
// Small, shared building blocks reused across the redesigned screens.
// Kept in the theme package so they live next to tokens and shapes.
// ─────────────────────────────────────────────────────────────────────────

/**
 * Small mono-uppercase label, used everywhere in the handoff as a section
 * caption (e.g. "YOU ARE AT", "HABIT NAME", "PREVIEW · SAMPLED FROM GEMMA").
 */
@Composable
fun MonoSectionLabel(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text.uppercase(LocalConfiguration.current.locales[0]),
        style = MonoLabelTiny,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
        modifier = modifier,
    )
}

/**
 * Horizontal "mono · dash · mono" context marker, like
 *   ── wed · apr 18 · evening ──
 * Used at the top of the home screen.
 */
@Composable
fun MonoContextStrip(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = "\u2500\u2500 ${text.lowercase(LocalConfiguration.current.locales[0])} \u2500\u2500",
        style = MonoLabelTiny,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
        modifier = modifier,
    )
}

/**
 * Context strip card (warm "soft" background) that the home and habit editor
 * use for contextual meta info — "YOU ARE AT · HOME · NEXT WINDOW · 18–21".
 */
@Composable
fun ContextStrip(
    leadingLabel: String,
    leadingValue: String,
    trailingLabel: String,
    trailingValue: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant, UnReminderShapes.small)
            .padding(horizontal = Dimens.lg, vertical = Dimens.md),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        ContextStripSlot(
            label = leadingLabel,
            value = leadingValue,
            alignEnd = false,
        )
        ContextStripSlot(
            label = trailingLabel,
            value = trailingValue,
            alignEnd = true,
        )
    }
}

@Composable
private fun ContextStripSlot(
    label: String,
    value: String,
    alignEnd: Boolean,
) {
    val horizontalAlignment = if (alignEnd) {
        androidx.compose.ui.Alignment.End
    } else {
        androidx.compose.ui.Alignment.Start
    }
    androidx.compose.foundation.layout.Column(horizontalAlignment = horizontalAlignment) {
        MonoSectionLabel(label)
        Spacer(Modifier.width(Dimens.xs))
        Text(
            text = value,
            style = SansBodyStrong,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/**
 * Subtle bug-report icon overlaid at the top-end of a header Box, used on
 * list screens to reach the Feedback screen.
 */
@Composable
fun FeedbackIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    IconButton(
        onClick = onClick,
        modifier = modifier.padding(end = Dimens.md),
    ) {
        Icon(
            Icons.Default.BugReport,
            contentDescription = "Send Feedback",
            tint = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.6f),
        )
    }
}

/**
 * Filled or outlined action chip used on detail and timer screens.
 */
@Composable
fun ActionChip(
    label: String,
    filled: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val alpha = if (enabled) 1f else 0.4f
    val (bg, fg) = if (filled) {
        MaterialTheme.colorScheme.primary to MaterialTheme.colorScheme.onPrimary
    } else {
        Color.Transparent to MaterialTheme.colorScheme.onBackground
    }
    val borderColor = if (filled) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onBackground.copy(alpha = 0.2f)
    }
    Box(
        modifier = Modifier
            .background(bg.copy(alpha = alpha), UnReminderShapes.small)
            .border(BorderStroke(1.5.dp, borderColor.copy(alpha = alpha)), UnReminderShapes.small)
            .let { if (enabled) it.clickable(onClick = onClick) else it }
            .padding(horizontal = Dimens.md + 2.dp, vertical = Dimens.sm),
    ) {
        Text(text = label, style = SansBodyStrong, color = fg.copy(alpha = alpha))
    }
}

/**
 * The slim home-indicator style pill at the very bottom of each screen in
 * the handoff. Doesn't affect layout above it beyond its own height.
 */
@Composable
fun NavPill(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().padding(vertical = Dimens.sm),
        horizontalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .width(Dimens.navPillWidth)
                .background(
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                    shape = UnReminderShapes.small,
                )
                .padding(vertical = 2.dp),
        ) {
            // solid bar height handled by padding+background alone
        }
    }
}
