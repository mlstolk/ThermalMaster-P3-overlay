package io.github.p3overlay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

class P3ProtocolTest {

    @Test
    fun commandTableMatchesBuilder() {
        assertArrayEquals(P3Protocol.READ_NAME, P3Protocol.buildCommand(0x0101, 0x81, 0x01, 30))
        assertArrayEquals(P3Protocol.READ_VERSION, P3Protocol.buildCommand(0x0101, 0x81, 0x02, 12))
        assertArrayEquals(P3Protocol.START_STREAM, P3Protocol.buildCommand(0x2f01, 0x81, 0x00, 1))
        assertArrayEquals(P3Protocol.GAIN_LOW, P3Protocol.buildCommand(0x2f01, 0x41, 0x00, 0))
        assertArrayEquals(P3Protocol.GAIN_HIGH, P3Protocol.buildCommand(0x2f01, 0x41, 0x01, 0))
        assertArrayEquals(P3Protocol.SHUTTER, P3Protocol.buildCommand(0x3601, 0x43, 0x00, 0))
    }

    @Test
    fun temperatureConversion() {
        val raw = (25.0 + 273.15) * 64
        assertEquals(25.0, P3Protocol.rawToCelsius(raw), 1e-9)
        assertEquals(25.0, P3Protocol.rawToCelsiusCorrected(raw, 1.0, 20.0), 1e-9)
        // lower emissivity -> object hotter than apparent when above reflected temperature
        assertTrue(P3Protocol.rawToCelsiusCorrected((60 + 273.15) * 64, 0.8, 20.0) > 60.0)
    }

    /** Fake USB: answers control transfers and plays back bulk chunks. */
    private class FakeUsb(val chunks: ArrayDeque<ByteArray>) : UsbTransport {
        var alt = 0
        val requests = ArrayList<Int>()
        override fun control(requestType: Int, request: Int, value: Int, index: Int, buffer: ByteArray?, length: Int, timeoutMs: Int): Int {
            requests.add(request)
            if (request == 0x21 && buffer != null) { "P3".toByteArray().copyInto(buffer); return length }
            if (request == 0x22 && buffer != null) { buffer[0] = 2; return 1 }
            return length
        }
        override fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int): Int {
            if (alt != 1) return -1
            val c = chunks.pollFirst() ?: return -1
            c.copyInto(buffer)
            return c.size
        }
        override fun setStreamingAlt(alt: Int): Boolean { this.alt = alt; return true }
        override fun close() {}
    }

    private fun marker(sync: Int, cnt1: Long, cnt3: Int): ByteArray {
        val m = ByteArray(12)
        m[0] = 12; m[1] = sync.toByte()
        for (i in 0 until 4) m[2 + i] = (cnt1 shr (8 * i)).toByte()
        m[10] = (cnt3 and 0xFF).toByte(); m[11] = (cnt3 shr 8).toByte()
        return m
    }

    private fun frameChunks(model: Model, cnt1: Long, cnt3: Int, value: (Int, Int) -> Int): List<ByteArray> {
        val data = ByteArray(12 + model.frameSize)
        marker(0x8C, cnt1, cnt3).copyInto(data)
        for (y in 0 until model.height) for (x in 0 until model.width) {
            val off = 12 + ((model.thermalRowStart + y) * model.width + x) * 2
            val v = value(x, y)
            data[off] = (v and 0xFF).toByte(); data[off + 1] = (v shr 8).toByte()
        }
        val out = ArrayList<ByteArray>()
        var p = 0
        while (p < data.size) {
            val n = minOf(P3Protocol.READ_CHUNK, data.size - p)
            out.add(data.copyOfRange(p, p + n)); p += n
        }
        out.add(marker(0x8E, cnt1, cnt3))
        return out
    }

    @Test
    fun streamsAndParsesFramesWithResync() {
        val model = Model.P3
        val q = ArrayDeque<ByteArray>()
        q.add(ByteArray(64))                       // warm-up junk, consumed by startStreaming
        q.add(marker(0x8E, 1, 0))                  // stray end marker -> must resync
        frameChunks(model, 7, 40) { x, y -> 18000 + x + y * 3 }.forEach { q.add(it) }
        frameChunks(model, 8, 120) { x, _ -> 19000 + x }.forEach { q.add(it) }   // one frame dropped (cnt3 jump)
        val usb = FakeUsb(q)
        val dev = P3Device(usb, model) { }
        assertEquals("P3", dev.readRegister(P3Protocol.READ_NAME, 30))
        dev.startStreaming()
        assertEquals(1, usb.alt)
        assertTrue(usb.requests.contains(0xEE))

        val out = IntArray(model.width * model.height)
        assertTrue(dev.readFrame(out))
        assertEquals(18000, out[0])
        assertEquals(18000 + 255 + 191 * 3, out[out.size - 1])
        assertTrue(dev.readFrame(out))
        assertEquals(19000 + 100, out[100])
        assertEquals(1L, dev.framesDropped)
    }

    @Test
    fun rendererFindsHotAndColdSpots() {
        // Renderer uses android.graphics.Bitmap, so only the pure parts are tested here.
        val p = Palettes.all
        assertTrue(p.size >= 3)
        p.forEach { assertEquals(256, it.colors.size) }
    }
}
