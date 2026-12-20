package com.morsen.ts3xclient

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.*
import org.junit.Test

class UiRefreshTest {
    @Test fun stableReleaseComparison() {
        assertTrue(ReleaseUpdates.newerStableTag("v0.11.1", "0.11.0-beta"))
        assertTrue(ReleaseUpdates.newerStableTag("v0.12.0", "0.9.9"))
        assertTrue(ReleaseUpdates.newerStableTag("v1.0.0", "0.99.99"))
        assertFalse(ReleaseUpdates.newerStableTag("v0.11.0", "0.11.0-beta"))
        assertFalse(ReleaseUpdates.newerStableTag("v0.9.99", "0.11.0"))
        assertFalse(ReleaseUpdates.newerStableTag("v0.12.0-rc1", "0.11.0"))
        assertFalse(ReleaseUpdates.newerStableTag("invalid", "0.11.0"))
    }

    @Test fun headerMovesAtHalfScrollSpeedAndClampsAtBothEdges() {
        assertEquals(-10f, nextServerHeaderOffset(0f, 64f, -20f), 0f)
        assertEquals(-60f, nextServerHeaderOffset(-20f, 64f, -80f), 0f)
        assertEquals(-64f, nextServerHeaderOffset(-60f, 64f, -80f), 0f)
        assertEquals(-59f, nextServerHeaderOffset(-64f, 64f, 10f), 0f)
        assertEquals(-14f, nextServerHeaderOffset(-54f, 64f, 80f), 0f)
        assertEquals(0f, nextServerHeaderOffset(-14f, 64f, 80f), 0f)
        assertEquals(0f, nextServerHeaderOffset(0f, 0f, -10f), 0f)
        assertEquals(-35f, nextServerHeaderOffset(-64f, 40f, 10f), 0f)
    }

    @Test fun nestedChannelIndentationFollowsDepthAndFitsViewport() {
        assertEquals(0, channelTreeIndentDp(0, 360))
        assertEquals(12, channelTreeIndentDp(1, 360))
        assertEquals(24, channelTreeIndentDp(2, 360))
        assertEquals(36, channelTreeIndentDp(3, 360))
        assertEquals(120, channelTreeIndentDp(Int.MAX_VALUE, 360))
        assertEquals(0, channelTreeIndentDp(-1, 360))
        assertEquals(12, channelTreeIndentDp(1, 240))
        assertEquals(24, channelTreeIndentDp(2, 240))
        assertEquals(80, channelTreeIndentDp(20, 240))
    }

    @Test fun updatePreviewHasNoRealReleaseUrl() {
        val preview = AvailableRelease.preview("0.11.0-beta")
        assertTrue(preview.isPreview)
        assertEquals("v0.11.1", preview.tag)
        assertNull(preview.url)
        val actual = AvailableRelease("v0.11.1")
        assertFalse(actual.isPreview)
        assertEquals("https://github.com/ravenmsc/ts3x-client/releases/tag/v0.11.1", actual.url)
    }

    @Test fun formatPreservesSelectedText() {
        val initial = TextFieldValue("Hello world", TextRange(11, 6))
        val result = applyChatFormat(initial, ChatFormat.BOLD)
        assertEquals("Hello [b]world[/b]", result.text)
        assertEquals(TextRange(9, 14), result.selection)
        assertEquals("[i][/i]", applyChatFormat(TextFieldValue(""), ChatFormat.ITALIC).text)
        assertEquals(TextRange(3), applyChatFormat(TextFieldValue(""), ChatFormat.UNDERLINE).selection)
    }

    @Test fun qrRoundTripKeepsTheOriginalInvite() {
        val link = "ts3x://server/add?host=example.org&port=9987&name=%D0%A2%D0%B5%D1%81%D1%82"
        val matrix = inviteQrMatrix(link)
        val pixels = IntArray(matrix.width * matrix.height) { i ->
            if (matrix[i % matrix.width, i / matrix.width]) 0xff000000.toInt() else 0xffffffff.toInt()
        }
        val result = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(
            RGBLuminanceSource(matrix.width, matrix.height, pixels))))
        assertEquals(link, result.text)
    }
}
