package app.conduit.android.ui

import android.app.UiModeManager
import android.content.Context
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import app.conduit.android.ui.theme.AppearanceSettings
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.isHighContrast

/**
 * Material 3 theme. The theme (Dark, Light or System) and accent come from
 * Settings > Appearance ([AppearanceSettings]); dark amber is the default.
 * Dynamic color is OFF: colors come from Conduit/Theme.swift.
 */
@Composable
fun ConduitTheme(
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val system = isSystemInDarkTheme()
    LaunchedEffect(system) { AppearanceSettings.systemDark = system }
    ObserveHighContrast()
    // Read here so the scheme follows the pick; the colors read the same state.
    val darkTheme = when (AppearanceSettings.preference) {
        app.conduit.android.ui.theme.ThemePreference.DARK -> true
        app.conduit.android.ui.theme.ThemePreference.LIGHT -> false
        app.conduit.android.ui.theme.ThemePreference.SYSTEM -> system
    }
    // The system bars' icons follow the app's theme, not the phone's.
    val activity = LocalContext.current as? ComponentActivity
    SideEffect {
        activity?.enableEdgeToEdge(
            statusBarStyle = if (darkTheme) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
            else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = if (darkTheme) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
            else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
    }
    val colorScheme = if (darkTheme) {
        darkColorScheme(
            primary = ConduitColors.Accent,
            onPrimary = ConduitColors.Background,
            secondary = ConduitColors.AccentSoft,
            background = ConduitColors.Background,
            onBackground = ConduitColors.TextPrimary,
            surface = ConduitColors.Surface,
            onSurface = ConduitColors.TextPrimary,
            surfaceVariant = ConduitColors.SurfaceVariant,
            onSurfaceVariant = ConduitColors.TextSecondary,
            surfaceContainerLowest = ConduitColors.Background,
            surfaceContainerLow = ConduitColors.Background,
            surfaceContainer = ConduitColors.Surface,
            surfaceContainerHigh = ConduitColors.Surface,
            surfaceContainerHighest = ConduitColors.SurfaceVariant,
            outline = ConduitColors.CardStroke,
            outlineVariant = ConduitColors.Divider,
            error = ConduitColors.Attention,
        )
    } else {
        lightColorScheme(
            primary = ConduitColors.Accent,
            onPrimary = ConduitColors.Background,
            secondary = ConduitColors.AccentSoft,
            background = ConduitColors.Background,
            onBackground = ConduitColors.TextPrimary,
            surface = ConduitColors.Surface,
            onSurface = ConduitColors.TextPrimary,
            surfaceVariant = ConduitColors.SurfaceVariant,
            onSurfaceVariant = ConduitColors.TextSecondary,
            surfaceContainerLowest = ConduitColors.Background,
            surfaceContainerLow = ConduitColors.Background,
            surfaceContainer = ConduitColors.Surface,
            surfaceContainerHigh = ConduitColors.Surface,
            surfaceContainerHighest = ConduitColors.SurfaceVariant,
            outline = ConduitColors.CardStroke,
            outlineVariant = ConduitColors.Divider,
            error = ConduitColors.Attention,
        )
    }
    MaterialTheme(
        colorScheme = colorScheme,
        typography = ConduitTypography,
        content = content,
    )
}

/** Dynamic `sp`-scaled typography proportioned after Hermes Conduit's iOS type ramp. */
val ConduitTypography: Typography = Typography(
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 17.sp,
        lineHeight = 22.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 23.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 20.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 19.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        lineHeight = 14.sp,
    ),
)

/** Clean monospace code text style with dynamic `sp` scaling. */
val ConduitCodeTextStyle: TextStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontWeight = FontWeight.Normal,
    fontSize = 13.sp,
    lineHeight = 19.sp,
)

/** Applies OpenType tabular numerals (`tnum`) for timers, timestamps, counts, and metrics. */
fun TextStyle.tabularNumbers(): TextStyle = copy(fontFeatureSettings = "tnum")

/**
 * Keeps [AppearanceSettings.highContrast] current from the system color
 * contrast (API 34+) and the high-contrast-text setting (API 26+), so
 * tertiary text can rise to secondary. All reads are best-effort.
 */
@Composable
private fun ObserveHighContrast() {
    val context = LocalContext.current
    DisposableEffect(context) {
        val uiMode = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        fun refresh() {
            val contrast = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                runCatching { uiMode?.contrast }.getOrNull()
            } else {
                null
            }
            val secure = runCatching {
                Settings.Secure.getInt(context.contentResolver, "high_text_contrast_enabled", 0)
            }.getOrDefault(0)
            AppearanceSettings.highContrast = isHighContrast(contrast, secure)
        }
        refresh()
        var unregisterContrast: () -> Unit = {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && uiMode != null) {
            val listener = UiModeManager.ContrastChangeListener { refresh() }
            val added = runCatching {
                uiMode.addContrastChangeListener(context.mainExecutor, listener)
            }.isSuccess
            unregisterContrast = {
                if (added) runCatching { uiMode.removeContrastChangeListener(listener) }
            }
        }
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                refresh()
            }
        }
        runCatching {
            context.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor("high_text_contrast_enabled"),
                false,
                observer,
            )
        }
        onDispose {
            unregisterContrast()
            runCatching { context.contentResolver.unregisterContentObserver(observer) }
        }
    }
}
