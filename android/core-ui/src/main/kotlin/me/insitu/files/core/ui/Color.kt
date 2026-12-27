package me.insitu.files.core.ui

import androidx.compose.ui.graphics.Color

/** Brand & neutral tokens from docs/04 section 1.2.1. */
object InSituBrandColors {
    val LightSurface = Color(0xFFF7F8F8)
    val LightSurfaceContainerLow = Color(0xFFFFFFFF)
    val LightSurfaceContainer = Color(0xFFEEF1F1)
    val LightOnSurface = Color(0xFF1D2425)
    val LightOnSurfaceVariant = Color(0xFF556263)
    val LightOutline = Color(0xFF5F6B6C)
    val LightOutlineVariant = Color(0xFFD2D9D9)
    val LightPrimary = Color(0xFF24565B)
    val LightOnPrimary = Color(0xFFFFFFFF)
    val LightPrimaryContainer = Color(0xFFD4E8E8)
    val LightOnPrimaryContainer = Color(0xFF12383C)
    val LightSecondaryContainer = Color(0xFFE3E9E8)
    val LightScrim = Color(0x7A000000)

    val DarkSurface = Color(0xFF121718)
    val DarkSurfaceContainerLow = Color(0xFF1B2223)
    val DarkSurfaceContainer = Color(0xFF232B2C)
    val DarkOnSurface = Color(0xFFE4EAEA)
    val DarkOnSurfaceVariant = Color(0xFFB2C0C1)
    val DarkOutline = Color(0xFF93A0A1)
    val DarkOutlineVariant = Color(0xFF394345)
    val DarkPrimary = Color(0xFF8ACCD1)
    val DarkOnPrimary = Color(0xFF0B3034)
    val DarkPrimaryContainer = Color(0xFF1C4246)
    val DarkOnPrimaryContainer = Color(0xFFC8ECEE)
    val DarkSecondaryContainer = Color(0xFF2A3536)
    val DarkScrim = Color(0xA3000000)
}

/** A fixed semantic color triplet: foreground / container / onContainer. */
data class SemanticColorTriple(
    val foreground: Color,
    val container: Color,
    val onContainer: Color
)

/**
 * Four locked semantic color groups (docs/04 section 1.2.2).
 * Never derived from wallpaper dynamic color.
 */
data class InSituSemanticColors(
    val localOnly: SemanticColorTriple,
    val modProtection: SemanticColorTriple,
    val aiBudget: SemanticColorTriple,
    val irreversible: SemanticColorTriple
)

val LightSemanticColors = InSituSemanticColors(
    localOnly = SemanticColorTriple(
        foreground = Color(0xFF1B6B54),
        container = Color(0xFFD8EFE6),
        onContainer = Color(0xFF0F4637)
    ),
    modProtection = SemanticColorTriple(
        foreground = Color(0xFF8A5400),
        container = Color(0xFFFBEAD0),
        onContainer = Color(0xFF5C3700)
    ),
    aiBudget = SemanticColorTriple(
        foreground = Color(0xFF3B4FA3),
        container = Color(0xFFE2E7FB),
        onContainer = Color(0xFF243273)
    ),
    irreversible = SemanticColorTriple(
        foreground = Color(0xFFA2352E),
        container = Color(0xFFFCE4E1),
        onContainer = Color(0xFF6E1F1A)
    )
)

val DarkSemanticColors = InSituSemanticColors(
    localOnly = SemanticColorTriple(
        foreground = Color(0xFF6BD4B2),
        container = Color(0xFF123D31),
        onContainer = Color(0xFFBFF2E1)
    ),
    modProtection = SemanticColorTriple(
        foreground = Color(0xFFE8B45E),
        container = Color(0xFF452F0D),
        onContainer = Color(0xFFF8DEB0)
    ),
    aiBudget = SemanticColorTriple(
        foreground = Color(0xFFA8B8FF),
        container = Color(0xFF253068),
        onContainer = Color(0xFFDCE3FF)
    ),
    irreversible = SemanticColorTriple(
        foreground = Color(0xFFF29B91),
        container = Color(0xFF4D1F1B),
        onContainer = Color(0xFFFFD7D2)
    )
)
