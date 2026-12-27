package me.insitu.files.core.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Spacing, radius and touch target tokens from docs/04 section 1.3.2. */
object InSituSpacing {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 24.dp
    val xxl = 32.dp
    val minTouchTarget = 48.dp
    val cardMinHeightComfort = 88.dp
    val cardMinHeightCompact = 64.dp
}

object InSituRadius {
    val radiusCard = 12.dp
    val radiusTile = 16.dp
    val radiusSheet = 28.dp
    val radiusChip = 8.dp
}

object InSituShapes {
    val card = RoundedCornerShape(InSituRadius.radiusCard)
    val tile = RoundedCornerShape(InSituRadius.radiusTile)
    val chip = RoundedCornerShape(InSituRadius.radiusChip)
}

/** Neutral source badge (docs/04 1.2.3: surfaceContainer + onSurfaceVariant). */
@Composable
fun NeutralTokenBadge(
    text: String,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    contentColor: Color = MaterialTheme.colorScheme.onSurfaceVariant
) {
    Surface(
        modifier = modifier,
        shape = InSituShapes.chip,
        color = containerColor,
        contentColor = contentColor
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = InSituSpacing.sm, vertical = InSituSpacing.xs),
            maxLines = 1
        )
    }
}

/** Semantic badge using fixed semantic triplet (icon slot must be supplied by caller for icon+text+color). */
@Composable
fun SemanticTokenBadge(
    text: String,
    triple: SemanticColorTriple,
    modifier: Modifier = Modifier,
    icon: (@Composable () -> Unit)? = null
) {
    Surface(
        modifier = modifier,
        shape = InSituShapes.chip,
        color = triple.container,
        contentColor = triple.onContainer
    ) {
        androidx.compose.foundation.layout.Row(
            modifier = Modifier.padding(horizontal = InSituSpacing.sm, vertical = InSituSpacing.xs),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(InSituSpacing.xs),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
        ) {
            if (icon != null) icon()
            Text(text = text, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
    }
}
