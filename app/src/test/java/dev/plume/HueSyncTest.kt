package dev.plume

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class HueSyncTest {
    @Test fun eachLightTakesItsSideOfTheScreen() {
        val w = 64; val h = 36
        val px = IntArray(w * h) { if (it % w < w / 2) 0xFF0000 else 0x0000FF } // red left half, blue right half
        val c = hueColors(px, w, h, listOf(HueChannel(0, -1.0, 0.0), HueChannel(1, 1.0, 0.0)))
        assertArrayEquals(floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f), c, 0.001f)
    }

    @Test fun topOfTheAreaIsTopOfTheScreen() {
        val w = 64; val h = 36
        val px = IntArray(w * h) { if (it / w < h / 2) 0x00FF00 else 0 } // green top half
        val c = hueColors(px, w, h, listOf(HueChannel(3, 0.0, 1.0), HueChannel(4, 0.0, -1.0)))
        assertEquals(1f, c[1], 0.001f)
        assertEquals(HUE_FLOOR, c[4], 0.001f) // black: a dim glow, not off
    }

    @Test fun blackBarsAreLeftOut() {
        val w = 64; val h = 36
        val px = IntArray(w * h) { if (it / w < 5 || it / w >= h - 5) 0x101010 else 0xFF8000 } // a 21:9 film: bars top and bottom
        val c = hueColors(px, w, h, listOf(HueChannel(0, 0.0, 1.0), HueChannel(1, 0.0, -1.0)))
        assertArrayEquals(floatArrayOf(1f, c[1], 0f, 1f, c[1], 0f), c, 0.001f)
        assert(c[1] > 0.4f) { "orange, not black" }
    }

    @Test fun dullColoursGetLivelier() {
        val w = 64; val h = 36
        val px = IntArray(w * h) { 0x806060 } // greyish red
        val c = hueColors(px, w, h, listOf(HueChannel(0, 0.0, 0.0)))
        assert(c[0] - c[1] > (0x80 - 0x60) / 255f) { "red pushed further from green: ${c.toList()}" }
    }

    @Test fun darkScenesKeepTheirHue() {
        val w = 64; val h = 36
        val px = IntArray(w * h) { 0x000004 } // almost black, blue
        val c = hueColors(px, w, h, listOf(HueChannel(0, 0.0, 0.0)))
        assertArrayEquals(floatArrayOf(0f, 0f, HUE_FLOOR), c, 0.001f)
    }

    @Test fun streamMessageLayout() {
        val area = "1a8d99cc-967b-44f2-9202-43f976c0fa6b"
        val m = hueStream(area, intArrayOf(7), floatArrayOf(1f, 0.5f, 0f))
        assertEquals("HueStream", String(m, 0, 9, Charsets.US_ASCII))
        assertEquals(2, m[9].toInt()) // API version 2.0
        assertEquals(area, String(m, 16, 36, Charsets.US_ASCII))
        assertEquals(52 + 7, m.size)
        assertEquals(7, m[52].toInt())
        assertArrayEquals(byteArrayOf(-1, -1, 0x7F, -1, 0, 0), m.copyOfRange(53, 59))
    }

    @Test fun cutsAreFollowedFasterThanFlicker() {
        val now = floatArrayOf(0.5f, 0.5f, 0.5f, 0f, 0f, 0f)
        hueEase(now, floatArrayOf(0.52f, 0.5f, 0.5f, 1f, 0f, 0f), 0.08f, 0.6f)
        val small = (now[0] - 0.5f) / 0.02f // share of the gap closed
        val cut = now[3] / 1f
        assertEquals(0.6f, cut, 0.001f)
        assert(small < 0.1f) { "flicker barely moves the light: $small" }
    }
}
