package com.roanyromano.rifflab.core

import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Pre/post-elaborazione di Basic Pitch (Spotify, Apache-2.0), porting fedele di
 * basic_pitch/inference.py e basic_pitch/note_creation.py (versione 0.4.0).
 * La rete (nmp.onnx) gira con ONNX Runtime nell'app; qui ci sono finestre, ricucitura e note.
 */
object BasicPitch {
    const val SR = 22050
    const val FFT_HOP = 256
    const val AUDIO_N_SAMPLES = SR * 2 - FFT_HOP          // 43844
    const val ANNOTATIONS_FPS = SR / FFT_HOP               // 86 (divisione intera, come in Python)
    const val ANNOT_N_FRAMES = ANNOTATIONS_FPS * 2         // 172
    const val N_OVERLAP_FRAMES = 30
    const val OVERLAP_LEN = N_OVERLAP_FRAMES * FFT_HOP     // 7680
    const val HOP_SIZE = AUDIO_N_SAMPLES - OVERLAP_LEN     // 36164
    const val MIDI_OFFSET = 21
    const val MAX_FREQ_IDX = 87

    /** Finestre di ingresso per la rete (audio mono a 22050 Hz). */
    fun windows(audio: FloatArray): List<FloatArray> {
        val padded = FloatArray(OVERLAP_LEN / 2 + audio.size)
        System.arraycopy(audio, 0, padded, OVERLAP_LEN / 2, audio.size)
        val out = ArrayList<FloatArray>()
        var i = 0
        while (i < padded.size) {
            val w = FloatArray(AUDIO_N_SAMPLES)
            System.arraycopy(padded, i, w, 0, minOf(AUDIO_N_SAMPLES, padded.size - i))
            out.add(w)
            i += HOP_SIZE
        }
        return out
    }

    /** Ricuce le uscite per finestra [172][bins] togliendo metà sovrapposizione per lato. */
    fun unwrap(perWindow: List<Array<FloatArray>>, originalLength: Int): Array<FloatArray> {
        val nOlap = N_OVERLAP_FRAMES / 2
        val rows = ArrayList<FloatArray>()
        for (w in perWindow) for (t in nOlap until w.size - nOlap) rows.add(w[t])
        val n = floor(originalLength * (ANNOTATIONS_FPS.toDouble() / SR)).toInt()
        return Array(minOf(n, rows.size)) { rows[it] }
    }

    fun frameTimes(n: Int): DoubleArray {
        val windowOffset = (FFT_HOP.toDouble() / SR) * (ANNOT_N_FRAMES - AUDIO_N_SAMPLES.toDouble() / FFT_HOP) + 0.0018
        return DoubleArray(n) { it * FFT_HOP.toDouble() / SR - windowOffset * floor(it.toDouble() / ANNOT_N_FRAMES) }
    }

    data class RawNote(val startFrame: Int, val endFrame: Int, val pitch: Int, val amplitude: Double)

    private fun hzToMidi(f: Double) = 12 * (ln(f / 440.0) / ln(2.0)) + 69

    /** output_to_notes_polyphonic con gli stessi parametri di default di predict(). */
    fun notes(
        framesIn: Array<FloatArray>, onsetsIn: Array<FloatArray>,
        onsetThresh: Double = 0.5, frameThresh: Double = 0.3, minNoteLen: Int = 6,
        inferOnsets: Boolean = true, maxFreq: Double? = null, minFreq: Double? = null,
        melodiaTrick: Boolean = true, energyTol: Int = 11,
    ): List<RawNote> {
        val nFrames = framesIn.size
        if (nFrames == 0) return emptyList()
        val nF = framesIn[0].size
        val frames = Array(nFrames) { framesIn[it].copyOf() }
        var onsets = Array(nFrames) { onsetsIn[it].copyOf() }
        // constrain_frequency
        maxFreq?.let { val idx = (hzToMidi(it) - MIDI_OFFSET).roundToInt(); for (t in 0 until nFrames) for (f in maxOf(idx, 0) until nF) { onsets[t][f] = 0f; frames[t][f] = 0f } }
        minFreq?.let { val idx = (hzToMidi(it) - MIDI_OFFSET).roundToInt(); for (t in 0 until nFrames) for (f in 0 until minOf(idx, nF)) { onsets[t][f] = 0f; frames[t][f] = 0f } }
        if (inferOnsets) onsets = inferredOnsets(onsets, frames)

        // picchi locali nel tempo (scipy argrelmax, axis=0) sopra soglia; ordine: tempo decrescente
        val starts = ArrayList<IntArray>()
        for (t in 1 until nFrames - 1) for (f in 0 until nF) {
            val v = onsets[t][f]
            if (v > onsets[t - 1][f] && v > onsets[t + 1][f] && v >= onsetThresh) starts.add(intArrayOf(t, f))
        }
        starts.reverse()

        val rem = Array(nFrames) { frames[it].copyOf() }
        val out = ArrayList<RawNote>()
        for ((start, f) in starts.map { it[0] to it[1] }) {
            if (start >= nFrames - 1) continue
            var i = start + 1; var k = 0
            while (i < nFrames - 1 && k < energyTol) { if (rem[i][f] < frameThresh) k++ else k = 0; i++ }
            i -= k
            if (i - start <= minNoteLen) continue
            for (t in start until i) {
                rem[t][f] = 0f
                if (f < MAX_FREQ_IDX) rem[t][f + 1] = 0f
                if (f > 0) rem[t][f - 1] = 0f
            }
            var s = 0.0; for (t in start until i) s += frames[t][f]
            out.add(RawNote(start, i, f + MIDI_OFFSET, s / (i - start)))
        }
        if (melodiaTrick) {
            while (true) {
                var best = -1f; var bt = 0; var bf = 0
                for (t in 0 until nFrames) for (f in 0 until nF) if (rem[t][f] > best) { best = rem[t][f]; bt = t; bf = f }
                if (best <= frameThresh) break
                rem[bt][bf] = 0f
                fun clear(t: Int) { rem[t][bf] = 0f; if (bf < MAX_FREQ_IDX) rem[t][bf + 1] = 0f; if (bf > 0) rem[t][bf - 1] = 0f }
                var i = bt + 1; var k = 0
                while (i < nFrames - 1 && k < energyTol) { if (rem[i][bf] < frameThresh) k++ else k = 0; clear(i); i++ }
                val iEnd = i - 1 - k
                i = bt - 1; k = 0
                while (i > 0 && k < energyTol) { if (rem[i][bf] < frameThresh) k++ else k = 0; clear(i); i-- }
                val iStart = i + 1 + k
                if (iEnd - iStart <= minNoteLen) continue
                var s = 0.0; for (t in iStart until iEnd) s += frames[t][bf]
                out.add(RawNote(iStart, iEnd, bf + MIDI_OFFSET, s / (iEnd - iStart)))
            }
        }
        return out
    }

    private fun inferredOnsets(onsets: Array<FloatArray>, frames: Array<FloatArray>, nDiff: Int = 2): Array<FloatArray> {
        val nT = frames.size; val nF = frames[0].size
        val diff = Array(nT) { FloatArray(nF) { Float.MAX_VALUE } }
        for (n in 1..nDiff) for (t in 0 until nT) for (f in 0 until nF) {
            val prev = if (t - n >= 0) frames[t - n][f] else 0f
            diff[t][f] = minOf(diff[t][f], frames[t][f] - prev)
        }
        var dMax = 0f; var oMax = 0f
        for (t in 0 until nT) for (f in 0 until nF) {
            if (diff[t][f] < 0f || t < nDiff) diff[t][f] = 0f
            dMax = maxOf(dMax, diff[t][f]); oMax = maxOf(oMax, onsets[t][f])
        }
        return Array(nT) { t -> FloatArray(nF) { f ->
            val d = if (dMax > 0f) oMax * diff[t][f] / dMax else 0f
            maxOf(onsets[t][f], d)
        } }
    }

    /** Note in secondi, come le note_events di predict() (pitch bend esclusi). */
    fun toNotes(raw: List<RawNote>, nFrames: Int): List<Note> {
        val times = frameTimes(nFrames + 1)
        return raw.map { Note(it.pitch, times[it.startFrame], times[minOf(it.endFrame, nFrames)], it.amplitude) }
    }
}
