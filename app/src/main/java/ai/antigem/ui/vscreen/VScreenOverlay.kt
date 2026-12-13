package ai.antigem.ui.vscreen

import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SmartDisplay
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import ai.antigem.data.vscreen.VScreen
import ai.antigem.i18n.L
import ai.antigem.theme.ClaudeTerracotta
import kotlin.math.roundToInt

// Keep the button's position as the preview opens and closes or the window changes size.
private var bubblePosition by mutableStateOf(Offset(0f, 0.48f))

/** Opens the running virtual screen over the current page in MainActivity. */
@Composable
fun VScreenOverlay() {
    if (Build.VERSION.SDK_INT < VScreen.MIN_SDK) return
    val state by VScreen.state.collectAsStateWithLifecycle()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (!state.running || !lifecycle.isAtLeast(Lifecycle.State.RESUMED)) return

    var previewOpen by remember(state.displayId) { mutableStateOf(false) }
    if (!previewOpen) {
        VScreenBubble(onOpen = { previewOpen = true })
    } else {
        val activity = LocalActivity.current
        val minimize = { previewOpen = false }
        Dialog(
            onDismissRequest = minimize,
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
        ) {
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window
            SideEffect { window?.setWindowAnimations(0) }
            Box(
                modifier = Modifier.fillMaxSize().systemBarsPadding().imePadding(),
                contentAlignment = Alignment.Center
            ) {
                VScreenScreen(
                    onClose = minimize,
                    onLeave = {
                        minimize()
                        activity?.moveTaskToBack(true)
                    },
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .widthIn(max = 520.dp)
                        .fillMaxWidth()
                        .fillMaxHeight(0.92f)
                        .clip(MaterialTheme.shapes.extraLarge),
                    inOverlay = true
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VScreenBubble(onOpen: () -> Unit) {
    val size = 48.dp
    val sizePx = with(LocalDensity.current) { size.roundToPx() }
    val insets = WindowInsets.systemBars.union(WindowInsets.displayCutout).union(WindowInsets.imeAnimationTarget)
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().zIndex(1f).windowInsetsPadding(insets).padding(8.dp),
        contentAlignment = AbsoluteAlignment.TopLeft
    ) {
        val travelX = (constraints.maxWidth - sizePx).coerceAtLeast(0)
        val travelY = (constraints.maxHeight - sizePx).coerceAtLeast(0)
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f)),
            shadowElevation = 8.dp,
            modifier = Modifier
                .absoluteOffset {
                    IntOffset(
                        (bubblePosition.x * travelX).roundToInt(),
                        (bubblePosition.y * travelY).roundToInt()
                    )
                }
                .size(size)
                .pointerInput(travelX, travelY) {
                    detectDragGestures { change, delta ->
                        change.consume()
                        val (x, y) = bubblePosition
                        bubblePosition = Offset(
                            if (travelX > 0) (x + delta.x / travelX).coerceIn(0f, 1f) else x,
                            if (travelY > 0) (y + delta.y / travelY).coerceIn(0f, 1f) else y
                        )
                    }
                }
                .clickable(interactionSource = null, indication = null, role = Role.Button, onClick = onOpen)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Outlined.SmartDisplay,
                    contentDescription = L.vscreen.settingsCard.openVirtualScreen,
                    tint = ClaudeTerracotta,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}
