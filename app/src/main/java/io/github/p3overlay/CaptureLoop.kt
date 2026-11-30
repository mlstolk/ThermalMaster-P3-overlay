package io.github.p3overlay

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Background thread: opens the camera, streams frames, renders them and hands them to [onFrame].
 * Callbacks run on this thread; the receiver must post to the UI itself.
 */
class CaptureLoop(
    private val transportFactory: () -> UsbTransport,
    private val model: Model,
    private val renderer: ThermalRenderer,
    private val onFrame: (RenderedFrame) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onError: (String) -> Unit,
) : Thread("P3-capture") {

    @Volatile private var running = true
    private val shutterRequest = AtomicBoolean(false)
    private val gainRequest = AtomicInteger(-1)

    @Volatile var deviceInfo: String = ""
        private set

    fun requestShutter() = shutterRequest.set(true)
    fun requestGain(high: Boolean) = gainRequest.set(if (high) 1 else 0)
    fun shutdown() { running = false }

    override fun run() {
        var device: P3Device? = null
        try {
            onStatus("Camera openen…")
            device = P3Device(transportFactory(), model)
            val name = device.readRegister(P3Protocol.READ_NAME, 30)
            val fw = device.readRegister(P3Protocol.READ_VERSION, 12)
            deviceInfo = "${name.ifEmpty { model.label }} · fw $fw"
            onStatus("$deviceInfo · opwarmen (±3 s)…")
            device.startStreaming()

            val raw = IntArray(model.width * model.height)
            var bad = 0
            var fps = 0.0
            var count = 0
            var t0 = System.nanoTime()
            while (running) {
                if (shutterRequest.getAndSet(false)) device.triggerShutter()
                val g = gainRequest.getAndSet(-1)
                if (g >= 0) device.setGain(g == 1)

                if (!device.readFrame(raw)) {
                    if (++bad > 50) throw P3Exception("Te veel beschadigde beelden")
                    continue
                }
                bad = 0
                count++
                val now = System.nanoTime()
                if (now - t0 >= 1_000_000_000L) {
                    fps = count * 1e9 / (now - t0)
                    count = 0; t0 = now
                }
                onFrame(renderer.render(raw, fps))
            }
        } catch (e: Exception) {
            if (running) onError(e.message ?: e.toString())
        } finally {
            try { device?.close() } catch (_: Exception) { }
        }
    }
}
