package ai.antigem.i18n

import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.LayoutDirection

/**
 * [LanguageManager.version], handed down from GeminiTheme (and [ProvideAppLanguageDirection] for screens without
 * GeminiTheme). Static on purpose: when it changes, everything below recomposes once (so every [L] text is read
 * again in the new language), while reading a text costs nothing.
 */
val LocalLanguageVersion = staticCompositionLocalOf { 0 }

/** The Compose layout direction of the app's own chosen language (never inherited from the phone's system locale). */
fun appLayoutDirection(rtl: Boolean = LanguageManager.isRtl): LayoutDirection =
    if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr

/**
 * Aligns the hosting window/view tree's Android [View.layoutDirection] with the app's own language so native views,
 * dialogs, and text selection bars don't inherit RTL from an Arabic/Hebrew phone when the app is in an LTR language.
 */
fun syncViewLayoutDirection(view: View, rtl: Boolean = LanguageManager.isRtl) {
    val target = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
    val root = view.rootView
    root.layoutDirection = target
    if (view !== root) view.layoutDirection = target
}

/**
 * Provides [LocalLanguageVersion] and an explicit [LocalLayoutDirection] from [LanguageManager] for Compose roots
 * that don't wrap in `GeminiTheme`, and keeps the host view tree's layout direction in sync.
 */
@Composable
fun ProvideAppLanguageDirection(content: @Composable () -> Unit) {
    val languageVersion = LanguageManager.version
    val rtl = LanguageManager.isRtl
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect { syncViewLayoutDirection(view, rtl) }
    }
    CompositionLocalProvider(
        LocalLanguageVersion provides languageVersion,
        LocalLayoutDirection provides appLayoutDirection(rtl),
        content = content
    )
}
