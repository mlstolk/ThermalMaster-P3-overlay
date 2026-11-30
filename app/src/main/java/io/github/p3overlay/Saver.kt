package io.github.p3overlay

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Locale

/** Saves snapshots in open formats: PNG (what you saw), CSV (°C per pixel), 16-bit PGM (raw sensor). */
object Saver {
    private const val FOLDER = "P3Overlay"

    fun save(context: Context, name: String, mime: String, bytes: ByteArray, isImage: Boolean): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relPath = (if (isImage) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOWNLOADS) + "/" + FOLDER
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = if (isImage)
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val resolver = context.contentResolver
            val uri = resolver.insert(collection, values) ?: throw IOException("Opslaan mislukt: $name")
            resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: throw IOException("Opslaan mislukt: $name")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return "$relPath/$name"
        } else {
            val base = context.getExternalFilesDir(if (isImage) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOCUMENTS)
                ?: context.filesDir
            val dir = File(base, FOLDER).apply { mkdirs() }
            val file = File(dir, name)
            file.writeBytes(bytes)
            return file.absolutePath
        }
    }

    fun csv(raw: IntArray, width: Int, height: Int, emissivity: Double, reflectedC: Double): ByteArray {
        val sb = StringBuilder(width * height * 7)
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (x > 0) sb.append(',')
                val c = P3Protocol.rawToCelsiusCorrected(raw[y * width + x].toDouble(), emissivity, reflectedC)
                sb.append(String.format(Locale.ROOT, "%.2f", c))
            }
            sb.append('\n')
        }
        return sb.toString().toByteArray(Charsets.US_ASCII)
    }

    /** Binary 16-bit PGM, values in 1/64 Kelvin (big-endian, as the PGM spec requires). */
    fun pgm16(raw: IntArray, width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream(width * height * 2 + 32)
        out.write("P5\n$width $height\n65535\n".toByteArray(Charsets.US_ASCII))
        for (v in raw) {
            out.write((v shr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        return out.toByteArray()
    }
}
