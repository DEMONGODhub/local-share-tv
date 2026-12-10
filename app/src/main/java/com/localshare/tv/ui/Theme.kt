package com.localshare.tv.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

// Onyx and yellow, the same look as the phone app.
private fun scheme(a: Color) = darkColorScheme(
    primary = a, onPrimary = Color(0xFF14110A),
    primaryContainer = androidx.compose.ui.graphics.lerp(Color(0xFF19191B), a, .18f), onPrimaryContainer = androidx.compose.ui.graphics.lerp(a, Color.White, .4f),
    secondary = a, onSecondary = Color(0xFF000000),
    background = Color(0xFF0C0C0D), onBackground = Color(0xFFF2F2F0),
    surface = Color(0xFF19191B), onSurface = Color(0xFFF2F2F0),
    surfaceVariant = Color(0xFF222225), onSurfaceVariant = Color(0xFF9B9BA2),
    outline = Color(0xFF38383D), error = Color(0xFFF0745F), onError = Color(0xFF2A0A05),
)

/** A TV is always viewed in the dark, from a distance, so there is only the dark amber palette. */
@Composable
fun TvTheme(accent: Color = Color(0xFFFFD60A), content: @Composable () -> Unit) = MaterialTheme(colorScheme = scheme(accent), content = content)

/** Something you can reach with the remote: it grows and gets an amber ring while focused. */
@Composable
fun FocusCard(onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.07f else 1f, androidx.compose.animation.core.spring(dampingRatio = 0.55f, stiffness = 380f), label = "focusScale")
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(shape)
            .background(MaterialTheme.colorScheme.surface)
            .border(if (focused) 3.dp else 1.dp, if (focused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, shape)
            .onFocusChanged { focused = it.isFocused }
            .clickable(onClick = onClick),
    ) { content() }
}

/** QR drawn on white so it scans from across the room. */
@Composable
fun QrCode(content: String, size: Dp, description: String, modifier: Modifier = Modifier) {
    val matrix = remember(content) {
        QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
    }
    Canvas(modifier.size(size).clip(RoundedCornerShape(16.dp)).background(Color.White).padding(14.dp).semantics { contentDescription = description }) {
        val cell = this.size.width / matrix.width
        for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
            if (matrix.get(x, y)) drawRect(Color.Black, Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f))
        }
    }
}

/** A new screen fades in and settles from 97% size (220 ms), so moving between screens feels continuous. */
fun Modifier.enter(): Modifier = androidx.compose.ui.composed {
    val a = remember { androidx.compose.animation.core.Animatable(0f) }
    androidx.compose.runtime.LaunchedEffect(Unit) { a.animateTo(1f, androidx.compose.animation.core.tween(220, easing = androidx.compose.animation.core.FastOutSlowInEasing)) }
    graphicsLayer { alpha = a.value; val z = 0.97f + 0.03f * a.value; scaleX = z; scaleY = z }
}
