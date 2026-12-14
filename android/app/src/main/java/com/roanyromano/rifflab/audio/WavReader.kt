package com.roanyromano.rifflab.audio

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Lettore WAV PCM 16 bit in streaming (gli stem del server sono 44.1 kHz stereo PCM16).
 * Non carica il file in memoria: 6-9 stem da 5 minuti peserebbero centinaia di MB.
 */
class WavReader(file: File) : Closeable {
    private val raf = RandomAccessFile(file, "r")
    val sampleRate: Int
    val channels: Int
    private val dataOffset: Long
    val frames: Long
    private var bytes = ByteArray(0)

    init {
        val head = ByteArray(12)
        raf.readFully(head)
        if (String(head, 0, 4) != "RIFF" || String(head, 8, 4) != "WAVE") throw IOException("Non è un WAV")
        var sr = 0; var ch = 0; var bits = 0; var offset = -1L; var size = 0L
        val chunk = ByteArray(8)
        while (raf.filePointer < raf.length()) {
            raf.readFully(chunk)
            val id = String(chunk, 0, 4)
            val len = ByteBuffer.wrap(chunk, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
            when (id) {
                "fmt " -> {
                    val fmt = ByteArray(len.toInt()); raf.readFully(fmt)
                    val bb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                    val format = bb.short.toInt()
                    ch = bb.short.toInt(); sr = bb.int; bb.int; bb.short; bits = bb.short.toInt()
                    if (format != 1 && format != -2) throw IOException("WAV non PCM")
                }
                "data" -> { offset = raf.filePointer; size = minOf(len, raf.length() - offset); break }
                else -> raf.seek(raf.filePointer + len + (len and 1))
            }
        }
        if (offset < 0 || bits != 16) throw IOException("WAV PCM16 atteso")
        sampleRate = sr; channels = ch; dataOffset = offset
        frames = size / (2L * ch)
    }

    /**
     * Legge [count] frame a partire da [startFrame] come float stereo interleaved in [out]
     * (mono duplicato su due canali). Ritorna i frame letti (0 a fine file).
     */
    fun readStereo(startFrame: Long, count: Int, out: FloatArray): Int {
        if (startFrame >= frames) return 0
        val n = minOf(count.toLong(), frames - startFrame).toInt()
        val need = n * channels * 2
        if (bytes.size < need) bytes = ByteArray(need)
        raf.seek(dataOffset + startFrame * channels * 2)
        raf.readFully(bytes, 0, need)
        val sb = ByteBuffer.wrap(bytes, 0, need).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val k = 1f / 32768f
        if (channels == 1) {
            for (i in 0 until n) { val v = sb.get(i) * k; out[2 * i] = v; out[2 * i + 1] = v }
        } else {
            for (i in 0 until n) {
                out[2 * i] = sb.get(i * channels) * k
                out[2 * i + 1] = sb.get(i * channels + 1) * k
            }
        }
        return n
    }

    override fun close() = raf.close()
}
