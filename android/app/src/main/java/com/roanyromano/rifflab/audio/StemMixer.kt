package com.roanyromano.rifflab.audio

import com.roanyromano.rifflab.core.WavReader

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.File
import kotlin.concurrent.thread

/**
 * Mixer multitraccia in tempo reale: legge gli stem in streaming, applica
 * volume / mute / solo e suona con AudioTrack. Supporta loop A-B per studiare un passaggio.
 */
class StemMixer(files: Map<String, File>) {

    class Track(val name: String, val reader: WavReader) {
        @Volatile var volume = 1f
        @Volatile var mute = false
        @Volatile var solo = false
        @Volatile var forcedOff = false   // es. stem "chitarre tutte" quando si usano le parti SX/C/DX
    }

    val tracks: List<Track> = files.map { (n, f) -> Track(n, WavReader(f)) }
    val sampleRate: Int = tracks.firstOrNull()?.reader?.sampleRate ?: 44100
    val totalFrames: Long = tracks.maxOfOrNull { it.reader.frames } ?: 0L

    @Volatile var position: Long = 0L
        private set
    @Volatile var playing = false
        private set
    @Volatile var loopStart: Long? = null
    @Volatile var loopEnd: Long? = null
    @Volatile var masterVolume = 1f

    private var worker: Thread? = null
    private val lock = Any()

    fun track(name: String) = tracks.firstOrNull { it.name == name }

    /** Guadagno effettivo di una traccia, con la logica solo/mute delle console. */
    fun gainOf(t: Track): Float {
        if (t.forcedOff) return 0f
        val anySolo = tracks.any { it.solo && !it.forcedOff }
        return when {
            anySolo -> if (t.solo) t.volume else 0f
            t.mute -> 0f
            else -> t.volume
        }
    }

    fun gains(): Map<String, Float> = tracks.associate { it.name to gainOf(it) }

    fun seekTo(frame: Long) { synchronized(lock) { position = frame.coerceIn(0, totalFrames) } }

    fun play() {
        if (playing || tracks.isEmpty()) return
        if (position >= totalFrames) position = 0
        playing = true
        worker = thread(name = "rifflab-mixer", priority = Thread.MAX_PRIORITY) { renderLoop() }
    }

    fun pause() {
        playing = false
        worker?.join(500)
        worker = null
    }

    fun release() {
        pause()
        tracks.forEach { it.reader.close() }
    }

    private fun renderLoop() {
        val block = 2048
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_FLOAT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setBufferSizeInBytes(maxOf(minBuf, block * 8 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        val mix = FloatArray(block * 2)
        val tmp = FloatArray(block * 2)
        track.play()
        try {
            while (playing) {
                val start: Long = synchronized(lock) {
                    val ls = loopStart; val le = loopEnd
                    if (ls != null && le != null && le > ls && position >= le) position = ls
                    position
                }
                if (start >= totalFrames) { playing = false; break }
                val le = loopEnd
                val limit = if (le != null && loopStart != null && le > start) le else totalFrames
                val n = minOf(block.toLong(), limit - start).toInt().coerceAtLeast(1)
                mixBlock(start, n, mix, tmp)
                track.write(mix, 0, n * 2, AudioTrack.WRITE_BLOCKING)
                synchronized(lock) { if (position == start) position = start + n }
            }
        } finally {
            track.pause(); track.flush(); track.release()
        }
    }

    /** Somma gli stem attivi nel blocco [start, start+n). Usato anche dall'export. */
    fun mixBlock(start: Long, n: Int, out: FloatArray, tmp: FloatArray, readers: List<WavReader>? = null) {
        java.util.Arrays.fill(out, 0, n * 2, 0f)
        tracks.forEachIndexed { i, t ->
            val g = gainOf(t) * masterVolume
            if (g <= 0f) return@forEachIndexed
            val r = readers?.get(i) ?: t.reader
            val got = r.readStereo(start, n, tmp)
            for (k in 0 until got * 2) out[k] += tmp[k] * g
        }
        for (k in 0 until n * 2) out[k] = out[k].coerceIn(-1f, 1f)
    }
}
