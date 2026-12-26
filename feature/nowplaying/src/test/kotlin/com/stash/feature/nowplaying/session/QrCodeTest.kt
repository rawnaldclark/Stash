package com.stash.feature.nowplaying.session

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.stash.core.model.share.ShareLinks
import com.stash.core.ui.theme.StashTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The invite's QR code, read back from the pixels the sheet draws: what a friend's camera gets has to be the link. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QrCodeTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun read(bmp: Bitmap): String {
        val pixels = IntArray(bmp.width * bmp.height).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bmp.width, bmp.height, pixels)))).text
    }

    private fun drawn(text: String): Bitmap {
        rule.setContent {
            StashTheme(darkTheme = true) {
                Box(Modifier.background(Color.Black).padding(24.dp)) { QrCard(text, description = "QR", modifier = Modifier.width(216.dp)) }
            }
        }
        rule.waitForIdle()
        lateinit var bmp: Bitmap
        rule.runOnUiThread {
            val view = rule.activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bmp))
        }
        return bmp
    }

    @Test fun `a private session's code reads back as its invite link, on the dark sheet`() {
        val url = ShareLinks.roomUrl("R2YHWS55")
        assertThat(read(drawn(url))).isEqualTo(url)
    }

    @Test fun `a station's code reads back as its link`() {
        val url = ShareLinks.stationUrl("Ab3dEf9h")
        assertThat(read(drawn(url))).isEqualTo(url)
    }

    @Test fun `the runs cover every dark module once`() {
        val code = qrCode(ShareLinks.roomUrl("R2YHWS55"))!!
        for (y in 0 until code.size) {
            val dark = (0 until code.size).filter { code[it, y] }
            assertThat(code.runs(y).flatMap { (from, length) -> (from until from + length).toList() }).isEqualTo(dark)
        }
    }

    @Test fun `nothing to say is no code`() {
        assertThat(qrCode("")).isNull()
    }
}
