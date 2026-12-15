package com.roanyromano.rifflab.engine

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.roanyromano.rifflab.core.Dsp
import com.roanyromano.rifflab.core.WavWriter
import java.io.File
import java.nio.ByteOrder

/**
 * Decodifica qualsiasi formato supportato da Android (MP3, M4A/AAC, WebM/Opus, FLAC, WAV…)
 * in WAV PCM16 stereo a 44.1 kHz, il formato richiesto da Demucs.
 */
object AudioDecoder {
    const val TARGET_SR = 44100
    private const val MAX_SECONDS = 15 * 60

    /** Ritorna la durata in secondi. [uri] oppure [file]. */
    fun decodeToWav(context: Context, uri: Uri?, file: File?, out: File, progress: (Float) -> Unit): Double {
        val ex = MediaExtractor()
        if (uri != null) ex.setDataSource(context, uri, null) else ex.setDataSource(file!!.path)
        val track = (0 until ex.trackCount).firstOrNull {
            ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: throw UserError("Il file non contiene una traccia audio")
        ex.selectTrack(track)
        val fmt = ex.getTrackFormat(track)
        val mime = fmt.getString(MediaFormat.KEY_MIME)!!
        val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
        if (durUs > MAX_SECONDS * 1_000_000L) throw UserError("Brano troppo lungo (massimo 15 minuti)")
        var sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var floatPcm = false

        val codec = try { MediaCodec.createDecoderByType(mime) } catch (e: Exception) {
            throw UserError("Formato audio non supportato dal telefono ($mime)")
        }
        codec.configure(fmt, null, null, 0)
        codec.start()

        // se l'audio è già a 44.1 kHz scriviamo direttamente; altrimenti accumuliamo e ricampioniamo
        var writer: WavWriter? = null
        val left = GrowFloat(); val right = GrowFloat()
        val info = MediaCodec.BufferInfo()
        var inputDone = false; var outputDone = false
        var frames = 0L
        var stereo = FloatArray(0)
        try {
            while (!outputDone) {
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val buf = codec.getInputBuffer(i)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                        } else {
                            codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance()
                            if (durUs > 0) progress((ex.sampleTime.toDouble() / durUs).toFloat().coerceIn(0f, 1f))
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        sr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        floatPcm = of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    }
                    o >= 0 -> {
                        val buf = codec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        val n = info.size / ((if (floatPcm) 4 else 2) * ch)
                        if (stereo.size < n * 2) stereo = FloatArray(n * 2)
                        if (floatPcm) {
                            val fb = buf.asFloatBuffer()
                            for (k in 0 until n) { val l = fb.get(k * ch); stereo[2 * k] = l; stereo[2 * k + 1] = if (ch > 1) fb.get(k * ch + 1) else l }
                        } else {
                            val sb = buf.asShortBuffer()
                            for (k in 0 until n) {
                                val l = sb.get(k * ch) / 32768f
                                stereo[2 * k] = l; stereo[2 * k + 1] = if (ch > 1) sb.get(k * ch + 1) / 32768f else l
                            }
                        }
                        if (sr == TARGET_SR) {
                            if (writer == null) writer = WavWriter(out, TARGET_SR, 2)
                            writer.writeInterleaved(stereo, n)
                        } else {
                            for (k in 0 until n) { left.add(stereo[2 * k]); right.add(stereo[2 * k + 1]) }
                        }
                        frames += n
                        if (frames > MAX_SECONDS.toLong() * sr) throw UserError("Brano troppo lungo (massimo 15 minuti)")
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
        } finally {
            codec.stop(); codec.release(); ex.release()
            writer?.close()
        }
        if (frames == 0L) throw UserError("Nessun audio decodificato")
        if (sr != TARGET_SR) {
            val l = Dsp.resample(left.toArray(), sr, TARGET_SR)
            val r = Dsp.resample(right.toArray(), sr, TARGET_SR)
            WavWriter(out, TARGET_SR, 2).use { it.writePlanar(arrayOf(l, r), 0, l.size) }
        }
        return frames.toDouble() / sr
    }

    private class GrowFloat {
        private var a = FloatArray(1 shl 20); private var n = 0
        fun add(v: Float) { if (n == a.size) a = a.copyOf(a.size * 2); a[n++] = v }
        fun toArray() = a.copyOf(n)
    }
}
