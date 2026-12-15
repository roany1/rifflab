package com.roanyromano.rifflab.engine

import android.content.Context
import com.roanyromano.rifflab.core.BasicPitch
import com.roanyromano.rifflab.core.DemucsSeparator
import com.roanyromano.rifflab.core.Dsp
import com.roanyromano.rifflab.core.Effects
import com.roanyromano.rifflab.core.GuitarSplit
import com.roanyromano.rifflab.core.Midi
import com.roanyromano.rifflab.core.Note
import com.roanyromano.rifflab.core.Tab
import com.roanyromano.rifflab.core.WavReader
import com.roanyromano.rifflab.core.WavWriter
import com.roanyromano.rifflab.data.AppJson
import com.roanyromano.rifflab.data.ChainItem
import com.roanyromano.rifflab.data.Effect
import com.roanyromano.rifflab.data.EffectsReport
import com.roanyromano.rifflab.data.Job
import com.roanyromano.rifflab.data.Settings
import com.roanyromano.rifflab.data.Stem
import com.roanyromano.rifflab.data.Transcription
import com.roanyromano.rifflab.data.TuningRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import kotlin.coroutines.coroutineContext

/**
 * Motore dell'app "RiffLab" standalone: tutto sul telefono.
 * Demucs htdemucs_6s e Basic Pitch girano con ONNX Runtime; analisi effetti, split chitarre,
 * tempo e TAB vengono dal modulo core (stessi algoritmi del server, verificati sugli stessi test).
 */
class LocalEngine(private val context: Context) : Engine {
    override val needsServer = false
    override val canExportMp3 = false
    private val models = ModelManager(context)

    companion object {
        val LABELS = mapOf(
            "drums" to "Batteria", "bass" to "Basso", "vocals" to "Voce", "guitar" to "Chitarre (tutte)",
            "piano" to "Piano / tastiere", "other" to "Altro",
            "guitar_left" to "Chitarra SX", "guitar_center" to "Chitarra centro", "guitar_right" to "Chitarra DX",
        )
        val RANGES = mapOf("guitar" to (70.0 to 1400.0), "bass" to (30.0 to 400.0), "piano" to (27.5 to 4200.0),
            "vocals" to (80.0 to 1100.0), "other" to (40.0 to 4000.0))
        val GM = mapOf("guitar" to 29, "bass" to 33, "piano" to 0, "vocals" to 52, "other" to 48)
        val ORDER = listOf("drums", "bass", "vocals", "guitar", "piano", "other")
    }

    override fun stemDir(id: String) = File(context.filesDir, "jobs/$id").apply { mkdirs() }

    private fun saveJob(j: Job) = File(stemDir(j.id), "job.json").writeText(AppJson.encodeToString(Job.serializer(), j))

    override suspend fun open(id: String, progress: (String, Float) -> Unit): Job = withContext(Dispatchers.IO) {
        val f = File(stemDir(id), "job.json")
        if (!f.exists()) throw UserError("Brano non più disponibile sul telefono")
        AppJson.decodeFromString(Job.serializer(), f.readText())
    }

    override suspend fun process(source: Source, progress: (String, Float) -> Unit): Job = withContext(Dispatchers.IO) {
        val id = java.util.UUID.randomUUID().toString().replace("-", "").take(12)
        val dir = stemDir(id)
        try { pipeline(id, dir, source, progress) } catch (e: Throwable) { dir.deleteRecursively(); throw e }
    }

    private suspend fun pipeline(id: String, dir: File, source: Source, progress: (String, Float) -> Unit): Job {
        // 1) modello (solo la prima volta)
        if (!models.ready()) models.ensure { progress("Scarico il modello di separazione (115 MB, solo la prima volta)", it * 0.05f) }
        coroutineContext.ensureActive()

        // 2) sorgente -> WAV 44.1 kHz stereo
        var title = "Brano"
        val mix = File(dir, "mix.wav")
        when (source) {
            is Source.FileUri -> {
                title = displayName(source) ?: title
                progress("Decodifico l'audio", 0.05f)
                AudioDecoder.decodeToWav(context, source.uri, null, mix) { progress("Decodifico l'audio", 0.05f + 0.03f * it) }
            }
            is Source.Link -> {
                progress("Scarico l'audio dal link", 0.05f)
                val (file, name) = YouTube.download(source.url, dir) { progress("Scarico l'audio dal link", 0.05f + 0.02f * it) }
                title = name
                progress("Decodifico l'audio", 0.07f)
                AudioDecoder.decodeToWav(context, null, file, mix) { progress("Decodifico l'audio", 0.07f + 0.01f * it) }
                file.delete()
            }
        }
        val duration = WavReader(mix).use { it.frames / 44100.0 }

        // 3) separazione Demucs
        val ctx = coroutineContext
        OrtDemucs(models.file).use { model ->
            WavReader(mix).use { reader ->
                DemucsSeparator(model).separate(reader, dir,
                    progress = { progress("Separo gli strumenti (Demucs, sul telefono)", 0.08f + 0.70f * it) },
                    cancelled = { !ctx.isActive })
            }
        }
        val stems = ORDER.map { Stem(it, LABELS.getValue(it), "$it.wav", if (it == "guitar") "guitar" else "other") }.toMutableList()

        // 4) split chitarre SX / centro / DX (scritte su disco una alla volta per contenere la memoria)
        progress("Divido le chitarre per posizione stereo", 0.79f)
        val partNames = ArrayList<String>()
        var tempo = 120.0; var key = "C"
        run {
            val g = WavReader(File(dir, "guitar.wav")).use { it.readAllPlanar() }
            val n = g[0].size
            if (GuitarSplit.stereoWidth(g[0], g[1]) >= 0.04) {
                val (cl, cr) = GuitarSplit.center(g[0], g[1])
                val total = energy(g[0], g[1]) + 1e-12
                val shares = mapOf(
                    "guitar_left" to energyDiff(g[0], cl) / total,
                    "guitar_center" to energy(cl, cr) / total,
                    "guitar_right" to energyDiff(g[1], cr) / total)
                for ((name, share) in shares) {
                    if (share < 0.03) continue
                    WavWriter(File(dir, "$name.wav"), 44100, 2).use { w ->
                        val block = 1 shl 15
                        val l = FloatArray(block); val r = FloatArray(block)
                        var pos = 0
                        while (pos < n) {
                            val m = minOf(block, n - pos)
                            for (i in 0 until m) {
                                val k = pos + i
                                when (name) {
                                    "guitar_left" -> { l[i] = g[0][k] - cl[k]; r[i] = 0f }
                                    "guitar_center" -> { l[i] = cl[k]; r[i] = cr[k] }
                                    else -> { l[i] = 0f; r[i] = g[1][k] - cr[k] }
                                }
                            }
                            w.writePlanar(arrayOf(l, r), 0, m); pos += m
                        }
                    }
                    partNames.add(name)
                    stems.add(Stem(name, LABELS.getValue(name), "$name.wav", "guitar_part", Math.round(share * 1000) / 1000.0))
                }
            }
            coroutineContext.ensureActive()

            // 5) tempo, beat e tonalità (tonalità su chitarre + basso, primi 2 minuti)
            progress("Rilevo tempo e tonalità", 0.84f)
            val bass = WavReader(File(dir, "bass.wav")).use { it.readAllPlanar() }
            val kn = minOf(n, bass[0].size, 120 * 44100)
            val key22 = Dsp.resample(FloatArray(kn) { 0.5f * (g[0][it] + g[1][it] + bass[0][it] + bass[1][it]) }, 44100, 22050)
            key = Dsp.detectKey(key22, 22050)
        }
        val mono22 = WavReader(mix).use { r -> val a = r.readAllPlanar(); Dsp.resample(FloatArray(a[0].size) { 0.5f * (a[0][it] + a[1][it]) }, 44100, 22050) }
        val beats = Dsp.beatTrack(mono22, 22050)
        File(dir, "beats.txt").writeText(beats.times.joinToString("\n"))
        tempo = Math.round(beats.tempo * 10) / 10.0

        // 6) analisi effetti (al massimo 3 minuti per stem, per tenere bassi i tempi)
        val targets = listOf("guitar") + partNames
        val effects = LinkedHashMap<String, EffectsReport>()
        targets.forEachIndexed { i, name ->
            progress("Analizzo gli effetti: ${LABELS[name]}", 0.86f + 0.13f * i / targets.size)
            val a = WavReader(File(dir, "$name.wav")).use { it.readAllPlanar() }
            val max = minOf(a[0].size, 180 * 44100)
            val rep = Effects.analyze(a[0].copyOf(max), a[1].copyOf(max), 44100, tempo, isPart = name != "guitar")
            effects[name] = toModel(rep)
            coroutineContext.ensureActive()
        }
        mix.delete()   // il mix originale non serve più: si ricostruisce dalla somma degli stem
        val job = Job(id = id, title = title, status = "done", stage = "Completato", progress = 1.0,
            duration_s = duration, tempo = tempo, key = key, guitar_split = partNames.isNotEmpty(),
            stems = stems, effects = effects)
        saveJob(job)
        progress("Completato", 1f)
        return job
    }

    private fun energy(l: FloatArray, r: FloatArray): Double { var s = 0.0; for (i in l.indices) s += l[i].toDouble() * l[i] + r[i].toDouble() * r[i]; return s }
    private fun energyDiff(a: FloatArray, b: FloatArray): Double { var s = 0.0; for (i in a.indices) { val d = a[i] - b[i]; s += d.toDouble() * d }; return s }

    private fun displayName(src: Source.FileUri): String? =
        context.contentResolver.query(src.uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0)?.substringBeforeLast('.') else null
        }

    // ------------------------------------------------------------------ trascrizione
    override suspend fun transcribe(job: Job, stem: String, tuning: String): Transcription = withContext(Dispatchers.IO) {
        val dir = stemDir(job.id)
        val instrument = if (stem.startsWith("guitar")) "guitar" else stem
        val a = WavReader(File(dir, "$stem.wav")).use { it.readAllPlanar() }
        val audio = Dsp.resample(FloatArray(a[0].size) { 0.5f * (a[0][it] + a[1][it]) }, 44100, BasicPitch.SR)
        val (frames, onsets) = OrtBasicPitch(context).use { it.infer(audio) {} }
        val (fmin, fmax) = RANGES[instrument] ?: RANGES.getValue("other")
        val raw = BasicPitch.notes(frames, onsets, minFreq = fmin, maxFreq = fmax)
        var notes: List<Note> = BasicPitch.toNotes(raw, frames.size).sortedWith(compareBy({ it.start }, { it.pitch }))
        if (notes.isNotEmpty()) {   // scarta note molto deboli (spesso bleed di altri strumenti)
            val thr = Dsp.percentile(DoubleArray(notes.size) { notes[it].velocity }, 15.0) * 0.8
            notes = notes.filter { it.velocity >= thr }
        }
        val tuningKey = when {
            instrument == "bass" -> "bass"
            instrument == "guitar" && (tuning == "auto" || tuning.isBlank()) -> Tab.autoTuning(notes)
            else -> tuning
        }
        val tun = Tab.TUNINGS[tuningKey] ?: Tab.TUNINGS.getValue("guitar")
        val beats = File(dir, "beats.txt").takeIf { it.exists() }?.readLines()?.mapNotNull { it.toDoubleOrNull() }?.toDoubleArray() ?: DoubleArray(0)
        val tempo = job.tempo ?: 120.0
        val hasTab = instrument == "guitar" || instrument == "bass"
        var events = Tab.quantize(notes, beats, tempo)
        if (hasTab) events = Tab.assignFrets(events, tun)
        val label = LABELS[stem] ?: stem
        val tex = Tab.toAlphaTex(events, tun, tempo, job.title, label, hasTab)
        val ascii = if (hasTab) Tab.toAscii(events, tun) else ""
        val tdir = File(dir, "transcriptions").apply { mkdirs() }
        File(tdir, "$stem.mid").writeBytes(Midi.write(notes, tempo, GM[instrument] ?: 48))
        Transcription(status = "done", stem = stem, instrument = instrument, tempo = tempo,
            tuning = if (hasTab) tun.map { Tab.midiName(it) } else null, n_notes = notes.size,
            alphatex = tex, ascii_tab = ascii, midi_file = "$stem.mid")
    }

    override suspend fun midiFile(job: Job, t: Transcription): File =
        File(stemDir(job.id), "transcriptions/${t.midi_file}").takeIf { it.exists() } ?: throw UserError("MIDI non disponibile")

    override suspend fun mp3Mix(job: Job, gains: Map<String, Float>, progress: (Float) -> Unit): File =
        throw UserError("L'MP3 è disponibile solo con il server: usa l'esportazione WAV.")

    override suspend fun status(): String = buildString {
        append("Tutto avviene sul telefono, senza server.\n\n")
        append(if (models.ready()) "✓ Modello di separazione scaricato (115 MB)." else "Il modello di separazione (115 MB) verrà scaricato al primo brano.")
        append("\n\nUn brano di 4 minuti richiede qualche minuto: tieni l'app aperta durante l'elaborazione.")
    }

    // ------------------------------------------------------------------ conversione modelli
    private fun toJson(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is Number -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        is String -> JsonPrimitive(v)
        is Map<*, *> -> JsonObject(v.entries.associate { (k, x) -> k.toString() to toJson(x) })
        else -> JsonPrimitive(v.toString())
    }

    private fun toModel(r: com.roanyromano.rifflab.core.EffectsReport) = EffectsReport(
        effects = r.effects.map { Effect(it.effect, it.detected, it.label, it.confidence, toJson(it.params) as JsonObject, it.description) },
        chain = r.chain.map { ChainItem(it.blocco, it.impostazioni) },
        tuning_reference = TuningRef(r.a4Hz, r.offsetCent),
        silent = r.silent,
    )
}

@Suppress("UNUSED_PARAMETER")
fun createEngine(context: Context, settings: Settings): Engine = LocalEngine(context)
