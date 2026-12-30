package ru.neroops.feature

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val Pine = Color(0xFF193E33)
val Sun = Color(0xFFF3C875)
val Cream = Color(0xFFF6F6F0)
private val Day =
    lightColorScheme(
        primary = Color(0xFF195546),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFD9E9DF),
        onPrimaryContainer = Pine,
        secondary = Color(0xFF854719),
        secondaryContainer = Color(0xFFFFE8C2),
        onSecondaryContainer = Color(0xFF5B330E),
        background = Cream,
        onBackground = Color(0xFF152E27),
        surface = Color(0xFFFFFEFA),
        onSurface = Color(0xFF19332C),
        surfaceVariant = Color(0xFFE9ECE4),
        onSurfaceVariant = Color(0xFF52665E),
        outline = Color(0xFF67796F),
        outlineVariant = Color(0xFFD9DDD4),
        surfaceContainer = Color(0xFFF0F1EB),
        surfaceContainerLow = Cream,
        surfaceContainerHighest = Color(0xFFE3E9E1),
        surfaceTint = Pine,
    )
private val Night =
    darkColorScheme(
        primary = Color(0xFF9ED9BC),
        onPrimary = Pine,
        primaryContainer = Color(0xFF25493F),
        onPrimaryContainer = Color(0xFFD9F7E7),
        background = Color(0xFF101D18),
        surface = Color(0xFF1B2A25),
        onSurface = Cream,
        onBackground = Cream,
        surfaceVariant = Color(0xFF273931),
        onSurfaceVariant = Color(0xFFBACBC1),
        secondary = Sun,
        secondaryContainer = Color(0xFF56401E),
        onSecondaryContainer = Sun,
        surfaceContainer = Color(0xFF1F3028),
        surfaceContainerLow = Color(0xFF182620),
        surfaceContainerHighest = Color(0xFF384840),
        outlineVariant = Color(0xFF3D554B),
        outline = Color(0xFF80988C),
        surfaceTint = Color(0xFF9ED9BC),
    )

@Composable
fun NeroTheme(content: @Composable () -> Unit) {
    val base = Typography()
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) Night else Day,
        typography =
            base.copy(
                headlineLarge =
                    base.headlineLarge.copy(
                        fontFamily = FontFamily.Serif,
                        fontWeight = FontWeight.Bold,
                        fontSize = 32.sp,
                        lineHeight = 38.sp,
                        letterSpacing = (-0.7).sp,
                    ),
                titleLarge = base.titleLarge.copy(
                    fontFamily = FontFamily.Serif,
                    fontWeight = FontWeight.Medium,
                    lineHeight = 28.sp,
                ),
                titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                bodySmall = base.bodySmall.copy(fontSize = 14.sp, lineHeight = 20.sp),
                labelMedium = base.labelMedium.copy(fontSize = 14.sp, lineHeight = 19.sp),
                labelLarge =
                    base.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp),
            ),
        shapes =
            Shapes(
                small = RoundedCornerShape(12.dp),
                medium = RoundedCornerShape(16.dp),
                large = RoundedCornerShape(22.dp),
                extraLarge = RoundedCornerShape(30.dp),
            ),
        content = content,
    )
}

@Composable
fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
fun FailureText(text: String) {
    Text(
        text,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
fun ActionButton(text: String, enabled: Boolean = true, action: () -> Unit) {
    Button(
        onClick = action,
        enabled = enabled,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
    ) {
        Text(text)
    }
}
