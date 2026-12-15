package com.roanyromano.rifflab.audio

import com.roanyromano.rifflab.core.WavReader

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Salvataggi nelle cartelle pubbliche (Musica/RiffLab, Download/RiffLab) via MediaStore. */
object Exporter {

    private fun insert(context: Context, collection: Uri, name: String, mime: String, dir: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, dir)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return context.contentResolver.insert(collection, values)
            ?: throw IllegalStateException("Impossibile creare $name")
    }

    private fun publish(context: Context, uri: Uri) {
        context.contentResolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null)
    }

    /**
     * Esporta il mix corrente (stessi volumi/mute/solo del mixer) in WAV 16 bit.
     * Due passate: la prima misura il picco per normalizzare senza clipping.
     */
    fun exportMix(context: Context, mixer: StemMixer, files: Map<String, File>, baseName: String,
                  range: LongRange? = null, onProgress: (Float) -> Unit): String {
        val readers = mixer.tracks.map { WavReader(files.getValue(it.name)) }
        try {
            val from = range?.first ?: 0L
            val to = range?.last ?: mixer.totalFrames
            val frames = (to - from).coerceAtLeast(0)
            val block = 8192
            val mix = FloatArray(block * 2); val tmp = FloatArray(block * 2)

            var peak = 0f
            var pos = from
            while (pos < to) {
                val n = minOf(block.toLong(), to - pos).toInt()
                mixRaw(mixer, readers, pos, n, mix, tmp)
                for (k in 0 until n * 2) peak = maxOf(peak, kotlin.math.abs(mix[k]))
                pos += n
                onProgress(0.5f * (pos - from) / frames.coerceAtLeast(1))
            }
            val scale = if (peak > 0.99f) 0.99f / peak else 1f

            val name = "$baseName.wav"
            val uri = insert(context, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, name, "audio/wav",
                Environment.DIRECTORY_MUSIC + "/RiffLab")
            context.contentResolver.openOutputStream(uri)!!.buffered(1 shl 16).use { out ->
                writeWavHeader(out, mixer.sampleRate, 2, frames)
                val bytes = ByteBuffer.allocate(block * 4).order(ByteOrder.LITTLE_ENDIAN)
                pos = from
                while (pos < to) {
                    val n = minOf(block.toLong(), to - pos).toInt()
                    mixRaw(mixer, readers, pos, n, mix, tmp)
                    bytes.clear()
                    for (k in 0 until n * 2) {
                        bytes.putShort((mix[k] * scale * 32767f).toInt().coerceIn(-32768, 32767).toShort())
                    }
                    out.write(bytes.array(), 0, n * 4)
                    pos += n
                    onProgress(0.5f + 0.5f * (pos - from) / frames.coerceAtLeast(1))
                }
            }
            publish(context, uri)
            return "Musica/RiffLab/$name"
        } finally {
            readers.forEach { it.close() }
        }
    }

    /** Somma senza clipping (la normalizzazione la fa exportMix). */
    private fun mixRaw(m: StemMixer, readers: List<WavReader>, start: Long, n: Int, out: FloatArray, tmp: FloatArray) {
        java.util.Arrays.fill(out, 0, n * 2, 0f)
        m.tracks.forEachIndexed { i, t ->
            val g = m.gainOf(t)
            if (g <= 0f) return@forEachIndexed
            val got = readers[i].readStereo(start, n, tmp)
            for (k in 0 until got * 2) out[k] += tmp[k] * g
        }
    }

    private fun writeWavHeader(out: OutputStream, sr: Int, ch: Int, frames: Long) {
        val data = frames * ch * 2
        val b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()); b.putInt((36 + data).toInt()); b.put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()); b.putInt(16); b.putShort(1); b.putShort(ch.toShort())
        b.putInt(sr); b.putInt(sr * ch * 2); b.putShort((ch * 2).toShort()); b.putShort(16)
        b.put("data".toByteArray()); b.putInt(data.toInt())
        out.write(b.array())
    }

    fun saveToDownloads(context: Context, name: String, mime: String, write: (OutputStream) -> Unit): String {
        val uri = insert(context, MediaStore.Downloads.EXTERNAL_CONTENT_URI, name, mime,
            Environment.DIRECTORY_DOWNLOADS + "/RiffLab")
        context.contentResolver.openOutputStream(uri)!!.use(write)
        publish(context, uri)
        return "Download/RiffLab/$name"
    }

    fun saveAudioFile(context: Context, src: File, name: String, mime: String): String {
        val uri = insert(context, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, name, mime,
            Environment.DIRECTORY_MUSIC + "/RiffLab")
        context.contentResolver.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out) } }
        publish(context, uri)
        return "Musica/RiffLab/$name"
    }
}
