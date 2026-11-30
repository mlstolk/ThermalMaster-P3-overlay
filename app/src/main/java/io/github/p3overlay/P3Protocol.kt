package io.github.p3overlay

/*
 * Thermal Master P1/P3 USB protocol.
 *
 * Ported from QtThermal (https://github.com/WereCatf/QtThermal, Apache-2.0),
 * see docs/P3_PROTOCOL.md there. Pure Kotlin, no Android classes, so it can be
 * unit tested on the JVM.
 */
object P3Protocol {
    const val VENDOR_ID = 0x3474
    const val PID_P3 = 0x45A2
    const val PID_P1 = 0x45C2

    const val MARKER_SIZE = 12
    const val READ_CHUNK = 16384
    const val CNT3_INCREMENT = 40
    const val CNT3_WRAP = 2048
    const val ENDPOINT_IN = 0x81

    /** Raw sensor values are 1/64 Kelvin. */
    const val TEMP_SCALE = 64.0
    const val KELVIN = 273.15

    fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { i -> s.substring(2 * i, 2 * i + 2).toInt(16).toByte() }

    // Pre-computed 18-byte commands (identical to QtThermal's Protocol.cpp)
    val READ_NAME = hex("0101810001000000000000001e0000004f90")
    val READ_VERSION = hex("0101810002000000000000000c0000001f63")
    val READ_SERIAL = hex("01018100070000000000000040000000104c")
    val START_STREAM = hex("012f81000000000000000000010000004930")
    val GAIN_LOW = hex("012f41000000000000000000000000003c3a")
    val GAIN_HIGH = hex("012f41000100000000000000000000004939")
    val SHUTTER = hex("01364300000000000000000000000000cd0b")

    /** CRC16-CCITT, poly 0x1021, init 0 (used to sanity-check the command table). */
    fun crc16(data: ByteArray, length: Int = data.size): Int {
        var crc = 0
        for (i in 0 until length) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if (crc and 0x8000 != 0) ((crc shl 1) xor 0x1021) and 0xFFFF else (crc shl 1) and 0xFFFF
            }
        }
        return crc
    }

    fun buildCommand(cmdType: Int, param: Int, reg: Int, respLen: Int): ByteArray {
        val c = ByteArray(18)
        c[0] = (cmdType and 0xFF).toByte(); c[1] = (cmdType shr 8).toByte()
        c[2] = (param and 0xFF).toByte(); c[3] = (param shr 8).toByte()
        c[4] = (reg and 0xFF).toByte(); c[5] = (reg shr 8).toByte()
        c[12] = (respLen and 0xFF).toByte(); c[13] = (respLen shr 8).toByte()
        val crc = crc16(c, 16)
        c[16] = (crc and 0xFF).toByte(); c[17] = (crc shr 8).toByte()
        return c
    }

    fun u16(b: ByteArray, off: Int): Int = (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
    fun u32(b: ByteArray, off: Int): Long =
        (u16(b, off).toLong()) or (u16(b, off + 2).toLong() shl 16)

    fun rawToCelsius(raw: Double): Double = raw / TEMP_SCALE - KELVIN

    /** Emissivity correction (Stefan-Boltzmann), as in QtThermal. */
    fun rawToCelsiusCorrected(raw: Double, emissivity: Double, reflectedC: Double): Double {
        val apparentK = raw / TEMP_SCALE
        if (emissivity >= 1.0 || emissivity <= 0.0) return apparentK - KELVIN
        val refl = reflectedC + KELVIN
        val a4 = apparentK * apparentK * apparentK * apparentK
        val r4 = refl * refl * refl * refl
        val o4 = ((a4 - (1.0 - emissivity) * r4) / emissivity).coerceAtLeast(0.0)
        return Math.sqrt(Math.sqrt(o4)) - KELVIN
    }
}

enum class Model(val pid: Int, val width: Int, val height: Int, val hfovDeg: Double, val label: String) {
    P1(P3Protocol.PID_P1, 160, 120, 50.0, "P1"),
    P3(P3Protocol.PID_P3, 256, 192, 56.0, "P3");

    val frameRows: Int get() = 2 * height + 2
    val frameSize: Int get() = 2 * frameRows * width
    val frameReadSize: Int get() = frameSize + 2 * P3Protocol.MARKER_SIZE
    val thermalRowStart: Int get() = height + 2
    val shutterSegment1: Int get() = 36 * width

    companion object {
        fun fromPid(pid: Int): Model = if (pid == P3Protocol.PID_P1) P1 else P3
        fun isSupported(vendorId: Int, productId: Int): Boolean =
            vendorId == P3Protocol.VENDOR_ID && (productId == P3Protocol.PID_P3 || productId == P3Protocol.PID_P1)
    }
}

/** Minimal USB operations needed by the camera; implemented on Android by AndroidUsbTransport. */
interface UsbTransport {
    /** Returns bytes transferred, or a negative value on failure. */
    fun control(requestType: Int, request: Int, value: Int, index: Int, buffer: ByteArray?, length: Int, timeoutMs: Int): Int
    /** Bulk IN read on the streaming endpoint. Returns bytes read or a negative value on error/timeout. */
    fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int): Int
    /** Select alternate setting 0 or 1 of the streaming interface (1). */
    fun setStreamingAlt(alt: Int): Boolean
    fun close()
}

class P3Exception(message: String) : Exception(message)

/**
 * The camera protocol on top of a [UsbTransport]. Not thread safe: use from one thread.
 */
class P3Device(private val usb: UsbTransport, val model: Model, private val sleeper: (Long) -> Unit = { Thread.sleep(it) }) {

    private val chunk = ByteArray(P3Protocol.READ_CHUNK)
    private val frameBuf = ByteArray(model.frameReadSize + model.shutterSegment1 + P3Protocol.READ_CHUNK)
    private val status = ByteArray(1)
    private val response = ByteArray(64)

    var bulkTimeoutMs = 1500
    var streaming = false
        private set
    var framesRead = 0L
        private set
    var framesDropped = 0L
        private set
    var markerMismatches = 0L
        private set
    private var lastCnt3 = 0

    private fun control(type: Int, req: Int, value: Int, index: Int, buf: ByteArray?, len: Int) {
        val r = usb.control(type, req, value, index, buf, len, 1000)
        if (r < 0) throw P3Exception("USB-besturing mislukt (verzoek 0x%02X)".format(req))
    }

    private fun send(cmd: ByteArray) = control(0x41, 0x20, 0, 0, cmd, cmd.size)
    private fun readStatus(): Int { control(0xC1, 0x22, 0, 0, status, 1); return status[0].toInt() and 0xFF }
    private fun readResponse(n: Int): ByteArray { control(0xC1, 0x21, 0, 0, response, n); return response.copyOf(n) }

    fun readRegister(cmd: ByteArray, length: Int): String {
        send(cmd); readStatus()
        val data = readResponse(length); readStatus()
        val end = data.indexOf(0).let { if (it < 0) data.size else it }
        return String(data, 0, end, Charsets.ISO_8859_1).trim()
    }

    private fun startCommand() {
        send(P3Protocol.START_STREAM); readStatus(); readResponse(1); readStatus()
    }

    fun startStreaming() {
        framesRead = 0; framesDropped = 0; markerMismatches = 0
        startCommand()
        sleeper(1000)
        if (!usb.setStreamingAlt(1)) throw P3Exception("Kan streaming niet inschakelen (alt 1)")
        control(0x40, 0xEE, 0, 1, null, 0)
        sleeper(2000)
        usb.bulkIn(chunk, chunk.size, 100)          // may time out during warm-up; ignored
        startCommand()
        streaming = true
    }

    fun stopStreaming() {
        if (streaming) {
            usb.setStreamingAlt(0)
            streaming = false
        }
    }

    /**
     * Collect [readSize] bytes of one frame, resynchronising on 12-byte marker chunks
     * exactly like QtThermal's readFrameBuffer().
     */
    private fun readFrameBuffer(readSize: Int) {
        var pos = 0
        var timeouts = 0
        var chunks = 0
        while (pos < readSize) {
            val n = usb.bulkIn(chunk, chunk.size, bulkTimeoutMs)
            if (n < 0) {
                timeouts++
                if (timeouts >= 8) throw P3Exception("Geen beeld van de camera (USB-timeout)")
                continue
            }
            if (++chunks > 4000) throw P3Exception("Beeldsynchronisatie mislukt")
            if (n == 0) continue
            val next = pos + n
            if ((n == P3Protocol.MARKER_SIZE && next < readSize) ||
                (next >= readSize && n != P3Protocol.MARKER_SIZE) ||
                next > frameBuf.size
            ) {
                pos = 0
                continue
            }
            System.arraycopy(chunk, 0, frameBuf, pos, n)
            pos = next
        }
    }

    /**
     * Read one frame and write the raw 16-bit thermal values (1/64 K) into [out]
     * (width*height). Returns false when the frame was inconsistent and should be skipped.
     */
    fun readFrame(out: IntArray): Boolean {
        if (!streaming) throw P3Exception("Camera streamt niet")
        val size = model.frameReadSize
        readFrameBuffer(size)
        val cnt1Start = P3Protocol.u32(frameBuf, 2)
        val endOff = size - P3Protocol.MARKER_SIZE
        val cnt1End = P3Protocol.u32(frameBuf, endOff + 2)
        val cnt3 = P3Protocol.u16(frameBuf, endOff + 10)
        if (cnt1Start != cnt1End) {
            markerMismatches++
            return false
        }
        if (framesRead > 0) {
            val expected = (lastCnt3 + P3Protocol.CNT3_INCREMENT) % P3Protocol.CNT3_WRAP
            val diff = ((cnt3 - expected) % P3Protocol.CNT3_WRAP + P3Protocol.CNT3_WRAP) % P3Protocol.CNT3_WRAP
            if (diff > P3Protocol.CNT3_INCREMENT / 2 && diff < P3Protocol.CNT3_WRAP - P3Protocol.CNT3_INCREMENT) {
                framesDropped += (diff / P3Protocol.CNT3_INCREMENT).toLong()
            }
        }
        framesRead++
        lastCnt3 = cnt3
        extractThermal(frameBuf, model, out)
        return true
    }

    fun triggerShutter() {
        send(P3Protocol.SHUTTER); readStatus()
        // after a manual shutter the camera sends one oddly segmented frame: read and drop it
        readFrameBuffer(model.frameReadSize + model.shutterSegment1)
    }

    fun setGain(high: Boolean) {
        send(if (high) P3Protocol.GAIN_HIGH else P3Protocol.GAIN_LOW); readStatus()
    }

    fun close() {
        try { stopStreaming() } catch (_: Exception) { }
        usb.close()
    }

    companion object {
        /** Thermal rows start after the IR brightness rows and 2 metadata rows. */
        fun extractThermal(frame: ByteArray, model: Model, out: IntArray) {
            val w = model.width
            val base = P3Protocol.MARKER_SIZE
            for (row in 0 until model.height) {
                var src = base + (model.thermalRowStart + row) * w * 2
                var dst = row * w
                for (col in 0 until w) {
                    out[dst++] = (frame[src].toInt() and 0xFF) or ((frame[src + 1].toInt() and 0xFF) shl 8)
                    src += 2
                }
            }
        }
    }
}
