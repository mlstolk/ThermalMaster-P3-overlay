package io.github.p3overlay

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager

/**
 * [UsbTransport] on top of Android's USB host API (no root, no libusb).
 * Interface 0 = control, interface 1 alt 0 = idle, alt 1 = streaming with bulk IN 0x81.
 */
class AndroidUsbTransport private constructor(
    private val connection: UsbDeviceConnection,
    private val control: UsbInterface,
    private val streamAlt0: UsbInterface,
    private val streamAlt1: UsbInterface,
    private val endpointIn: UsbEndpoint,
) : UsbTransport {

    override fun control(
        requestType: Int, request: Int, value: Int, index: Int,
        buffer: ByteArray?, length: Int, timeoutMs: Int,
    ): Int = connection.controlTransfer(requestType, request, value, index, buffer, length, timeoutMs)

    override fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int): Int =
        connection.bulkTransfer(endpointIn, buffer, length, timeoutMs)

    override fun setStreamingAlt(alt: Int): Boolean =
        connection.setInterface(if (alt == 1) streamAlt1 else streamAlt0)

    override fun close() {
        try { connection.releaseInterface(streamAlt0) } catch (_: Exception) { }
        try { connection.releaseInterface(control) } catch (_: Exception) { }
        connection.close()
    }

    companion object {
        fun open(manager: UsbManager, device: UsbDevice): AndroidUsbTransport {
            var control: UsbInterface? = null
            var alt0: UsbInterface? = null
            var alt1: UsbInterface? = null
            for (i in 0 until device.interfaceCount) {
                val itf = device.getInterface(i)
                when {
                    itf.id == 0 && control == null -> control = itf
                    itf.id == 1 && itf.alternateSetting == 0 -> alt0 = itf
                    itf.id == 1 && itf.alternateSetting == 1 -> alt1 = itf
                }
            }
            if (control == null || alt0 == null || alt1 == null) {
                throw P3Exception("Onverwachte USB-indeling (interfaces: ${device.interfaceCount})")
            }
            var ep: UsbEndpoint? = null
            for (k in 0 until alt1.endpointCount) {
                val e = alt1.getEndpoint(k)
                if (e.address == P3Protocol.ENDPOINT_IN) ep = e
            }
            if (ep == null) {
                for (k in 0 until alt1.endpointCount) {
                    val e = alt1.getEndpoint(k)
                    if (e.direction == UsbConstants.USB_DIR_IN && e.type == UsbConstants.USB_ENDPOINT_XFER_BULK) ep = e
                }
            }
            if (ep == null) throw P3Exception("Streaming-endpoint niet gevonden")

            val conn = manager.openDevice(device)
                ?: throw P3Exception("Kan de camera niet openen (geen USB-toestemming?)")
            if (!conn.claimInterface(control, true) || !conn.claimInterface(alt0, true)) {
                conn.close()
                throw P3Exception("Kan de USB-interfaces niet claimen")
            }
            return AndroidUsbTransport(conn, control, alt0, alt1, ep)
        }
    }
}
