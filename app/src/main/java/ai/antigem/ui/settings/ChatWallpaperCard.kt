package ai.antigem.ui.settings

import ai.antigem.i18n.L
import ai.antigem.ui.components.launchPickVisualMedia
import ai.antigem.ui.settings.search.searchableSetting
import ai.antigem.theme.ChatWallpaper
import ai.antigem.theme.ClaudeTerracotta
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.themeHasWallpaper
import ai.antigem.theme.themeWallpaperPreview
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.roundToInt
import androidx.compose.foundation.selection.toggleable
import ai.antigem.ui.components.mergedIntoRow

/**
 * Settings → Themes: what shows behind the chat and the sidebar. The theme's own wallpaper (themes that have one),
 * none, or the user's picture: then a preview, Change picture, how much it fades (never below what keeps the text
 * readable, see [ChatWallpaper.minFade]) and Soften (a light blur).
 */
@Composable
fun ChatWallpaperCard(cardBg: Color) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val mode = ChatWallpaper.mode
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            if (!ChatWallpaper.setPicture(context, uri)) {
                android.widget.Toast.makeText(context, L.settings.chatWallpaper.couldNotOpen, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
    // a phone with no photo picker makes this contract fall back to an OPEN_DOCUMENT picker, which can be missing
    // altogether (issue #298): launchPickVisualMedia asks the contract's own intent first
    fun choosePicture() = pick.launchPickVisualMedia(context, PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = cardBg,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
        modifier = Modifier.searchableSetting(
            SettingsSection.THEMES, L.settings.chatWallpaper.title, hint = L.settings.chatWallpaper.hint,
            keywords = "background picture image photo"
        ).fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp)) {
            Text(L.settings.chatWallpaper.title, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
            Text(L.settings.chatWallpaper.hint, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
            Spacer(Modifier.height(10.dp))

            // Theme's · None · My picture
            Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                @Composable
                fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
                    Text(
                        text = label,
                        fontSize = 12.5.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) ClaudeTerracotta else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (selected) ClaudeTerracotta.copy(alpha = 0.14f) else Color.Transparent)
                            .border(1.dp, if (selected) ClaudeTerracotta.copy(alpha = 0.45f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f), RoundedCornerShape(14.dp))
                            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
                Choice(L.settings.chatWallpaper.theme, mode == ChatWallpaper.Mode.THEME) { ChatWallpaper.select(ChatWallpaper.Mode.THEME) }
                Choice(L.settings.chatWallpaper.none, mode == ChatWallpaper.Mode.NONE) { ChatWallpaper.select(ChatWallpaper.Mode.NONE) }
                Choice(L.settings.chatWallpaper.picture, mode == ChatWallpaper.Mode.PICTURE) {
                    // no picture yet: pick one first (the mode switches once it is saved)
                    if (ChatWallpaper.pictureReady) ChatWallpaper.select(ChatWallpaper.Mode.PICTURE) else choosePicture()
                }
            }

            if (mode == ChatWallpaper.Mode.THEME && !themeHasWallpaper(ThemeManager.current)) {
                Spacer(Modifier.height(8.dp))
                Text(L.settings.chatWallpaper.themeHasNone, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
            }

            if (mode == ChatWallpaper.Mode.PICTURE) {
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // the look as the chat shows it: the picture under its fade, with two lines of "text" on it
                    Box(
                        Modifier
                            .size(width = 64.dp, height = 104.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
                            .themeWallpaperPreview()
                            .clickable(onClickLabel = L.settings.chatWallpaper.changePicture) { choosePicture() }
                    ) {
                        Column(Modifier.align(Alignment.Center).padding(8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            repeat(3) { i ->
                                Box(
                                    Modifier
                                        .height(4.dp)
                                        .width(if (i == 2) 26.dp else 44.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(MaterialTheme.colorScheme.onBackground.copy(alpha = 0.85f))
                                )
                            }
                        }
                    }
                    Spacer(Modifier.width(14.dp))
                    OutlinedButton(onClick = { choosePicture() }, shape = RoundedCornerShape(10.dp)) {
                        Text(L.settings.chatWallpaper.changePicture, fontSize = 13.sp)
                    }
                }

                // fade: the user's choice, raised to what the theme's text needs on this picture
                val bg = MaterialTheme.colorScheme.background
                val text = MaterialTheme.colorScheme.onBackground
                val least = ChatWallpaper.minFade(bg, text)
                val shown = max(ChatWallpaper.fade, least)
                Spacer(Modifier.height(10.dp))
                Text(
                    L.settings.chatWallpaper.fadeValue((shown * 100).roundToInt()),
                    fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface
                )
                Slider(
                    value = ChatWallpaper.fade,
                    onValueChange = { ChatWallpaper.changeFade(it) },
                    valueRange = 0f..0.95f,
                    colors = SliderDefaults.colors(thumbColor = ClaudeTerracotta, activeTrackColor = ClaudeTerracotta)
                )
                if (least > ChatWallpaper.fade) {
                    Text(
                        L.settings.chatWallpaper.atLeastValueHere((least * 100).roundToInt()),
                        fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                }

                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier
                        .searchableSetting(
                            SettingsSection.THEMES, L.settings.chatWallpaper.soften, hint = L.settings.chatWallpaper.softenHint,
                            keywords = "blur wallpaper"
                        )
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        // one TalkBack item with its on/off state (same tap and ripple as before)
                        .toggleable(value = ChatWallpaper.soften, role = Role.Switch) { ChatWallpaper.changeSoften(it) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(L.settings.chatWallpaper.soften, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                        Text(L.settings.chatWallpaper.softenHint, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                    }
                    Switch(
                        checked = ChatWallpaper.soften,
                        onCheckedChange = { ChatWallpaper.changeSoften(it) },
                        colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = ClaudeTerracotta),
                        modifier = Modifier.mergedIntoRow()
                    )
                }
            }
        }
    }
}
