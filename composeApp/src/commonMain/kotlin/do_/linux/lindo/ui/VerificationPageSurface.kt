package do_.linux.lindo.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp

internal fun computeVerificationCardHeightDp(maxHeightDp: Float, expanded: Boolean): Float {
    val available = maxHeightDp.coerceAtLeast(0f)
    return if (expanded) available else (available - 32f).coerceIn(0f, 380f)
}

/** Shared presentation; verification uses a compact centered card matching desktop, while general web pages stay full-screen. */
@Composable
internal fun VerificationPageSurface(
    verification: Boolean,
    expanded: Boolean,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit
) {
    val palette = LocalPalette.current
    if (!verification) {
        Box(
            Modifier
                .fillMaxSize()
                .background(palette.canvas)
                .windowInsetsPadding(WindowInsets.statusBars)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .imePadding()
        ) {
            content()
        }
        return
    }

    val cardBg = if (palette.isDark) Color(0xFF1A1E28) else palette.cardSurface
    val cardBorder = if (palette.isDark) Color.White.copy(alpha = 0.08f) else palette.hairline
    val cardShape = RoundedCornerShape(16.dp)

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.50f))
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding()
    ) {
        Box(
            Modifier
                .matchParentSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                )
        )
        // Keep the mobile document wide enough on narrow phones and in split screen.
        val horizontalInset = if (expanded) 0.dp else ((maxWidth - 340.dp) / 2f).coerceIn(0.dp, 16.dp)
        val cardHeight = computeVerificationCardHeightDp(maxHeight.value, expanded).dp
        Box(
            Modifier
                .align(Alignment.Center)
                .padding(horizontal = horizontalInset)
                .then(if (expanded) Modifier else Modifier.widthIn(max = 420.dp))
                .fillMaxWidth()
                .height(cardHeight)
                .shadow(
                    elevation = if (palette.isDark) 20.dp else 12.dp,
                    shape = cardShape,
                    clip = false,
                    ambientColor = Color.Black.copy(alpha = 0.45f),
                    spotColor = Color.Black.copy(alpha = 0.55f)
                )
                .clip(cardShape)
                .background(cardBg)
                .border(0.5.dp, cardBorder, cardShape)
        ) {
            // Behind the native view: block outside-dismiss taps inside the card without consuming WebView gestures.
            Box(
                Modifier
                    .matchParentSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {}
                    .clearAndSetSemantics {}
            )
            content()
        }
    }
}
