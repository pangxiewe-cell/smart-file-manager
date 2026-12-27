package me.insitu.files.core.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MailOutline
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.insitu.files.core.domain.model.VirtualCategory
import me.insitu.files.core.ui.InSituRadius
import me.insitu.files.core.ui.InSituSemanticColors
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.R
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
fun formatFileSize(bytes: Long): String {
    val units = listOf(
        stringResource(R.string.insitu_ui_size_unit_b),
        stringResource(R.string.insitu_ui_size_unit_kb),
        stringResource(R.string.insitu_ui_size_unit_mb),
        stringResource(R.string.insitu_ui_size_unit_gb),
        stringResource(R.string.insitu_ui_size_unit_tb)
    )
    return formatBytesWithUnits(bytes, units, Locale.getDefault())
}

fun formatBytesWithUnits(bytes: Long, units: List<String>, locale: Locale): String {
    val safeUnits = if (units.isEmpty()) listOf("B", "KB", "MB", "GB", "TB") else units
    if (bytes < 1024L) return "${bytes.coerceAtLeast(0L)} ${safeUnits[0]}"
    var value = bytes.toDouble()
    var unitIndex = 0
    while (value >= 1024.0 && unitIndex < safeUnits.lastIndex) {
        value /= 1024.0
        unitIndex++
    }
    val number = if (value >= 100.0) {
        String.format(locale, "%.0f", value)
    } else {
        String.format(locale, "%.1f", value)
    }
    return "$number ${safeUnits[unitIndex]}"
}

@Composable
fun formatDate(ms: Long): String {
    val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.getDefault())
    return formatter.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate())
}

@Composable
fun formatDateOrUnknown(ms: Long?): String =
    if (ms == null) stringResource(R.string.insitu_ui_time_unknown) else formatDate(ms)

@Composable
fun formatDateTime(ms: Long): String {
    val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.getDefault())
    return formatter.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))
}

@Composable
fun formatCount(count: Int): String {
    if (count >= 10_000) return stringResource(R.string.insitu_ui_count_over_limit)
    return rememberCountFormat(count)
}

@Composable
private fun rememberCountFormat(count: Int): String =
    NumberFormat.getIntegerInstance(Locale.getDefault()).format(count)

@Composable
fun categoryLabel(category: VirtualCategory): String = when (category) {
    VirtualCategory.APK -> stringResource(R.string.insitu_ui_category_apk)
    VirtualCategory.ARCHIVE -> stringResource(R.string.insitu_ui_category_archive)
    VirtualCategory.IMAGE -> stringResource(R.string.insitu_ui_category_image)
    VirtualCategory.VIDEO -> stringResource(R.string.insitu_ui_category_video)
    VirtualCategory.DOCUMENT -> stringResource(R.string.insitu_ui_category_document)
    VirtualCategory.MOD_RESOURCE -> stringResource(R.string.insitu_ui_category_mod_resource)
    VirtualCategory.AUDIO -> stringResource(R.string.insitu_ui_category_audio)
    VirtualCategory.OTHER -> stringResource(R.string.insitu_ui_category_other)
}

fun categoryIcon(category: VirtualCategory): ImageVector = when (category) {
    VirtualCategory.APK -> Icons.Default.ShoppingCart
    VirtualCategory.ARCHIVE -> Icons.Default.Build
    VirtualCategory.IMAGE -> Icons.Default.Favorite
    VirtualCategory.VIDEO -> Icons.Default.PlayArrow
    VirtualCategory.DOCUMENT -> Icons.AutoMirrored.Filled.List
    VirtualCategory.MOD_RESOURCE -> Icons.Default.Settings
    VirtualCategory.AUDIO -> Icons.Default.Notifications
    VirtualCategory.OTHER -> Icons.Default.Info
}

@Composable
fun sourceBadgeLabel(badge: SourceBadge): String = when (badge) {
    SourceBadge.WECHAT -> stringResource(R.string.insitu_ui_source_wechat)
    SourceBadge.QQ -> stringResource(R.string.insitu_ui_source_qq)
    SourceBadge.DOWNLOAD -> stringResource(R.string.insitu_ui_source_download)
    SourceBadge.BAIDU_NETDISK -> stringResource(R.string.insitu_ui_source_baidu_netdisk)
    SourceBadge.QUARK -> stringResource(R.string.insitu_ui_source_quark)
    SourceBadge.ALIYUNPAN -> stringResource(R.string.insitu_ui_source_aliyunpan)
    SourceBadge.THUNDER -> stringResource(R.string.insitu_ui_source_thunder)
    SourceBadge.PAN123 -> stringResource(R.string.insitu_ui_source_pan123)
    SourceBadge.BT -> stringResource(R.string.insitu_ui_source_bt)
    SourceBadge.ALBUM -> stringResource(R.string.insitu_ui_source_album)
    SourceBadge.INBOX -> stringResource(R.string.insitu_ui_source_inbox)
    SourceBadge.CUSTOM -> stringResource(R.string.insitu_ui_source_custom)
    SourceBadge.NONE -> stringResource(R.string.insitu_ui_source_none)
}

fun sourceBadgeIcon(badge: SourceBadge): ImageVector = when (badge) {
    SourceBadge.WECHAT -> Icons.Default.Email
    SourceBadge.QQ -> Icons.Default.Person
    SourceBadge.DOWNLOAD -> Icons.Default.Refresh
    SourceBadge.BAIDU_NETDISK -> Icons.Default.Home
    SourceBadge.QUARK -> Icons.Default.Search
    SourceBadge.ALIYUNPAN -> Icons.Default.Notifications
    SourceBadge.THUNDER -> Icons.Default.PlayArrow
    SourceBadge.PAN123 -> Icons.Default.Info
    SourceBadge.BT -> Icons.Default.Share
    SourceBadge.ALBUM -> Icons.Default.Star
    SourceBadge.INBOX -> Icons.Default.MailOutline
    SourceBadge.CUSTOM -> Icons.Default.Settings
    SourceBadge.NONE -> Icons.Default.Info
}

data class BadgeVisual(
    val text: String,
    val description: String,
    val icon: ImageVector,
    val containerColor: Color,
    val contentColor: Color
)

@Composable
fun protectionBadgeVisual(badge: ProtectionBadge): BadgeVisual {
    val colors: InSituSemanticColors = InSituTheme.semanticColors
    val neutralContainer = MaterialTheme.colorScheme.surfaceContainer
    val neutralContent = MaterialTheme.colorScheme.onSurfaceVariant
    return when (badge) {
        ProtectionBadge.LOCAL_ONLY -> BadgeVisual(
            text = stringResource(R.string.insitu_ui_badge_local_only),
            description = stringResource(R.string.insitu_ui_badge_local_only_a11y),
            icon = Icons.Default.Lock,
            containerColor = colors.localOnly.container,
            contentColor = colors.localOnly.onContainer
        )
        ProtectionBadge.MOD_PROTECTION -> BadgeVisual(
            text = stringResource(R.string.insitu_ui_badge_mod_protection),
            description = stringResource(R.string.insitu_ui_badge_mod_protection_a11y),
            icon = Icons.Default.CheckCircle,
            containerColor = colors.modProtection.container,
            contentColor = colors.modProtection.onContainer
        )
        ProtectionBadge.OLD_APK -> BadgeVisual(
            text = stringResource(R.string.insitu_ui_badge_old_apk),
            description = stringResource(R.string.insitu_ui_badge_old_apk_a11y),
            icon = Icons.Default.Info,
            containerColor = colors.modProtection.container,
            contentColor = colors.modProtection.onContainer
        )
        ProtectionBadge.STALE_DOWNLOAD_FRAGMENT -> BadgeVisual(
            text = stringResource(R.string.insitu_ui_badge_stale_fragment),
            description = stringResource(R.string.insitu_ui_badge_stale_fragment_a11y),
            icon = Icons.Default.Warning,
            containerColor = colors.modProtection.container,
            contentColor = colors.modProtection.onContainer
        )
        ProtectionBadge.TORRENT_METADATA -> BadgeVisual(
            text = stringResource(R.string.insitu_ui_badge_torrent_metadata),
            description = stringResource(R.string.insitu_ui_badge_torrent_metadata_a11y),
            icon = Icons.AutoMirrored.Filled.List,
            containerColor = neutralContainer,
            contentColor = neutralContent
        )
    }
}

@Composable
fun InsituBadge(
    text: String,
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    contentDescription: String? = null
) {
    val semanticsModifier = if (contentDescription != null) {
        Modifier.semantics { this.contentDescription = contentDescription }
    } else {
        Modifier
    }
    Surface(
        modifier = modifier.then(semanticsModifier),
        shape = RoundedCornerShape(InSituRadius.radiusChip),
        color = containerColor,
        contentColor = contentColor
    ) {
        Row(
            modifier = Modifier.padding(horizontal = InSituSpacing.sm, vertical = InSituSpacing.xs),
            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = contentColor
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun InsituNeutralBadge(
    text: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    contentDescription: String? = null
) {
    InsituBadge(
        text = text,
        icon = icon,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
        contentDescription = contentDescription
    )
}

@Composable
fun InsituSemanticBadge(
    text: String,
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    contentDescription: String? = null
) {
    InsituBadge(
        text = text,
        icon = icon,
        containerColor = containerColor,
        contentColor = contentColor,
        modifier = modifier,
        contentDescription = contentDescription
    )
}

fun middleEllipsis(text: String, maxChars: Int = 42): String {
    if (text.length <= maxChars || maxChars < 5) return text
    val headLength = (maxChars * 2) / 5
    val tailLength = maxChars - headLength - 1
    return text.take(headLength) + "\u2026" + text.takeLast(tailLength)
}

@Composable
fun MonoPathText(
    path: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    maxLines: Int = Int.MAX_VALUE
) {
    Text(
        text = path,
        modifier = modifier,
        style = MaterialTheme.typography.bodyMedium.copy(
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Normal
        ),
        color = color,
        maxLines = maxLines,
        overflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Visible
    )
}
