package com.stash.feature.nowplaying.session

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlin.math.floor

/** The empty border a camera needs around a QR code, in its modules: the standard's own. */
internal const val QR_QUIET = 4

/** A QR code as its square of modules, [size] a side; true is dark. The quiet border isn't in it. */
internal class QrCode(val size: Int, private val dark: BooleanArray) {
    operator fun get(x: Int, y: Int): Boolean = dark[y * size + x]

    /** The dark runs of row [y], as first module to length: a run is one rectangle, so no hairlines show between modules. */
    fun runs(y: Int): List<Pair<Int, Int>> = buildList {
        var x = 0
        while (x < size) {
            if (!get(x, y)) { x++; continue }
            val from = x
            while (x < size && get(x, y)) x++
            add(from to x - from)
        }
    }
}

/** [text] as a QR code, or null when it can't be one (nothing to say, or too long). */
internal fun qrCode(text: String): QrCode? = runCatching {
    val hints = mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M)
    // 0 by 0 asks for one pixel a module, whatever size the text comes to.
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
    QrCode(matrix.width, BooleanArray(matrix.width * matrix.width) { i -> matrix.get(i % matrix.width, i / matrix.width) })
}.getOrNull()

/** Dark modules on white in every theme: a camera reads that best, and some read nothing else. */
private val QrInk = Color(0xFF0D0D18)

/** [text] as a QR code on its white card, square; draws nothing when it can't be one. [description]: what TalkBack says. */
@Composable
internal fun QrCard(text: String, description: String, modifier: Modifier = Modifier) {
    val code = remember(text) { qrCode(text) } ?: return
    Canvas(
        modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(20.dp))
            .background(Color.White)
            .semantics { contentDescription = description; role = Role.Image },
    ) {
        // Whole pixels a module, so every edge is sharp; what is left over joins the border.
        val module = floor(size.minDimension / (code.size + QR_QUIET * 2)).coerceAtLeast(1f)
        val start = floor((size.minDimension - module * code.size) / 2)
        for (y in 0 until code.size) {
            for ((x, length) in code.runs(y)) {
                drawRect(QrInk, topLeft = Offset(start + x * module, start + y * module), size = Size(length * module, module))
            }
        }
    }
}
