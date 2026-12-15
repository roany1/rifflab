package com.roanyromano.rifflab.core

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Lettore WAV PCM 16 bit in streaming: non carica il file in memoria
 * (6-9 stem da 5 minuti peserebbero centinaia di MB).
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
                    if (len and 1L == 1L) raf.seek(raf.filePointer + 1)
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
     * Legge [count] frame da [startFrame] come float stereo interleaved in [out]
     * (mono duplicato). Ritorna i frame letti (0 a fine file).
     */
    fun readStereo(startFrame: Long, count: Int, out: FloatArray): Int {
        if (startFrame >= frames || startFrame < 0) return 0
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

    /** Legge tutto il file come due canali separati (per analisi su tracce singole). */
    fun readAllPlanar(): Array<FloatArray> {
        val n = frames.toInt()
        val l = FloatArray(n); val r = FloatArray(n)
        val block = 1 shl 16
        val tmp = FloatArray(block * 2)
        var pos = 0
        while (pos < n) {
            val got = readStereo(pos.toLong(), minOf(block, n - pos), tmp)
            if (got == 0) break
            for (i in 0 until got) { l[pos + i] = tmp[2 * i]; r[pos + i] = tmp[2 * i + 1] }
            pos += got
        }
        return arrayOf(l, r)
    }

    override fun close() = raf.close()
}

/** Scrittore WAV PCM16 in streaming; le dimensioni nell'header si aggiornano a close(). */
class WavWriter(file: File, val sampleRate: Int, val channels: Int = 2) : Closeable {
    private val raf = RandomAccessFile(file, "rw").apply { setLength(0); write(ByteArray(44)) }
    private var frames = 0L
    private var buf = ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN)

    /** Scrive [n] frame da canali planari (un array per canale), con saturazione a ±1. */
    fun writePlanar(ch: Array<FloatArray>, from: Int, n: Int) {
        val need = n * channels * 2
        if (buf.capacity() < need) buf = ByteBuffer.allocate(need).order(ByteOrder.LITTLE_ENDIAN)
        buf.clear()
        for (i in from until from + n) for (c in 0 until channels) {
            val v = (ch[c][i].coerceIn(-1f, 1f) * 32767f).toInt()
            buf.putShort(v.toShort())
        }
        raf.write(buf.array(), 0, need)
        frames += n
    }

    fun writeInterleaved(x: FloatArray, n: Int) {
        val need = n * channels * 2
        if (buf.capacity() < need) buf = ByteBuffer.allocate(need).order(ByteOrder.LITTLE_ENDIAN)
        buf.clear()
        for (i in 0 until n * channels) buf.putShort((x[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        raf.write(buf.array(), 0, need)
        frames += n
    }

    override fun close() {
        val data = frames * channels * 2
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt((36 + data).toInt()); h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(channels.toShort())
        h.putInt(sampleRate); h.putInt(sampleRate * channels * 2); h.putShort((channels * 2).toShort()); h.putShort(16)
        h.put("data".toByteArray()); h.putInt(data.toInt())
        raf.seek(0); raf.write(h.array())
        raf.close()
    }
}
