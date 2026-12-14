package com.roanyromano.rifflab.ui

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.roanyromano.rifflab.audio.Exporter
import com.roanyromano.rifflab.audio.StemMixer
import com.roanyromano.rifflab.data.ApiClient
import com.roanyromano.rifflab.data.Job
import com.roanyromano.rifflab.data.RecentSong
import com.roanyromano.rifflab.data.Settings
import com.roanyromano.rifflab.data.Transcription
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job as CJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

sealed interface Screen {
    data object Home : Screen
    data class Processing(val jobId: String) : Screen
    data class Song(val jobId: String) : Screen
}

/** Modalità chitarre nel mixer quando il server ha diviso lo stem in SX / centro / DX. */
enum class GuitarMode { ALL, SPLIT }

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Application get() = getApplication()
    val settings = Settings(app)
    private val api = ApiClient(settings)

    var screen by mutableStateOf<Screen>(Screen.Home); private set
    var job by mutableStateOf<Job?>(null); private set
    var stage by mutableStateOf(""); private set
    var progress by mutableStateOf(0f); private set
    var error by mutableStateOf<String?>(null)
    var message by mutableStateOf<String?>(null)
    var recent by mutableStateOf(settings.recent); private set

    var mixer by mutableStateOf<StemMixer?>(null); private set
    var guitarMode by mutableStateOf(GuitarMode.ALL); private set
    /** incrementato a ogni modifica del mixer, per ridisegnare i controlli */
    var mixerTick by mutableStateOf(0); private set
    var exportProgress by mutableStateOf<Float?>(null); private set

    val transcriptions = mutableStateMapOf<String, Transcription>()
    private var stemFiles: Map<String, File> = emptyMap()
    private var pollJob: CJob? = null

    // ------------------------------------------------------------ invio brano
    fun submitUri(uri: Uri) = launchSafe {
        stage = "Carico il file sul server"; progress = 0f
        screen = Screen.Processing("")
        val id = api.createJobFromUri(ctx.contentResolver, uri)
        follow(id)
    }

    fun submitUrl(link: String) = launchSafe {
        val clean = Regex("https?://\\S+").find(link)?.value ?: throw IllegalArgumentException("Link non valido")
        stage = "Invio il link"; progress = 0f
        screen = Screen.Processing("")
        follow(api.createJobFromUrl(clean))
    }

    fun open(song: RecentSong) = launchSafe {
        screen = Screen.Processing(song.id)
        follow(song.id)
    }

    private fun follow(id: String) {
        screen = Screen.Processing(id)
        pollJob?.cancel()
        pollJob = viewModelScope.launch { guarded {
            while (true) {
                val j = api.job(id)
                job = j
                stage = j.stage; progress = j.progress.toFloat() * 0.9f
                when (j.status) {
                    "done" -> { settings.remember(RecentSong(j.id, j.title)); recent = settings.recent
                                downloadStems(j); return@guarded }
                    "error" -> throw IllegalStateException(j.error ?: "Elaborazione fallita")
                }
                delay(2000)
            }
        } }
    }

    private suspend fun downloadStems(j: Job) {
        val dir = File(ctx.filesDir, "jobs/${j.id}").apply { mkdirs() }
        val files = LinkedHashMap<String, File>()
        j.stems.forEachIndexed { i, s ->
            val f = File(dir, s.file)
            if (!f.exists()) {
                stage = "Scarico ${s.label}"
                api.download(j.id, s.file, f) { p -> progress = 0.9f + 0.1f * (i + p) / j.stems.size }
            }
            files[s.name] = f
        }
        stemFiles = files
        val m = withContext(Dispatchers.IO) { StemMixer(files) }
        mixer?.release()
        mixer = m
        transcriptions.clear()
        chooseGuitarMode(if (j.guitar_split) GuitarMode.SPLIT else GuitarMode.ALL)
        screen = Screen.Song(j.id)
    }

    // ------------------------------------------------------------ mixer
    fun chooseGuitarMode(mode: GuitarMode) {
        val m = mixer ?: return
        val j = job ?: return
        guitarMode = if (j.guitar_split) mode else GuitarMode.ALL
        j.stems.forEach { s ->
            m.track(s.name)?.forcedOff = when (s.group) {
                "guitar" -> guitarMode == GuitarMode.SPLIT
                "guitar_part" -> guitarMode == GuitarMode.ALL
                else -> false
            }
        }
        mixerTick++
    }

    fun updateTrack(name: String, volume: Float? = null, mute: Boolean? = null, solo: Boolean? = null) {
        val t = mixer?.track(name) ?: return
        volume?.let { t.volume = it }; mute?.let { t.mute = it }; solo?.let { t.solo = it }
        mixerTick++
    }

    /** Preset pensati per suonarci sopra. */
    fun applyPreset(preset: String) {
        val m = mixer ?: return
        m.tracks.forEach { it.solo = false; it.mute = false; it.volume = 1f }
        when (preset) {
            "backing" -> m.tracks.filter { it.name.startsWith("guitar") }.forEach { it.mute = true }
            "guitars" -> m.tracks.filter { it.name.startsWith("guitar") }.forEach { it.solo = true }
            "no_lead" -> { chooseGuitarMode(GuitarMode.SPLIT); m.track("guitar_center")?.mute = true }
            "no_left" -> { chooseGuitarMode(GuitarMode.SPLIT); m.track("guitar_left")?.mute = true }
        }
        mixerTick++
    }

    fun togglePlay() { mixer?.let { if (it.playing) it.pause() else it.play() }; mixerTick++ }
    fun seek(frac: Float) { mixer?.let { it.seekTo((frac * it.totalFrames).toLong()) } }
    fun setLoopA() { mixer?.let { it.loopStart = it.position; if ((it.loopEnd ?: Long.MAX_VALUE) <= it.position) it.loopEnd = null }; mixerTick++ }
    fun setLoopB() { mixer?.let { m -> if ((m.loopStart ?: 0L) < m.position) m.loopEnd = m.position }; mixerTick++ }
    fun clearLoop() { mixer?.let { it.loopStart = null; it.loopEnd = null }; mixerTick++ }

    fun exportLocal(onlyLoop: Boolean) = launchSafe {
        val m = mixer ?: return@launchSafe
        val j = job ?: return@launchSafe
        val active = m.tracks.filter { m.gainOf(it) > 0f }.joinToString("+") { it.name.replace("guitar_", "g") }
        val ls = m.loopStart; val le = m.loopEnd
        val range = if (onlyLoop && ls != null && le != null) ls until le else null
        exportProgress = 0f
        val path = withContext(Dispatchers.IO) {
            Exporter.exportMix(ctx, m, stemFiles, safeName("${j.title} - $active"), range) {
                exportProgress = it
            }
        }
        exportProgress = null
        message = "Salvato in $path"
    }

    fun exportServerMp3() = launchSafe {
        val m = mixer ?: return@launchSafe
        val j = job ?: return@launchSafe
        exportProgress = 0f
        val name = api.serverMix(j.id, m.gains(), "mp3")
        val tmp = File(ctx.cacheDir, name)
        api.download(j.id, name, tmp) { exportProgress = it }
        val path = withContext(Dispatchers.IO) {
            Exporter.saveAudioFile(ctx, tmp, safeName("${j.title} - mix") + ".mp3", "audio/mpeg")
        }
        tmp.delete()
        exportProgress = null
        message = "Salvato in $path"
    }

    // ------------------------------------------------------------ trascrizione
    fun transcribe(stem: String, tuning: String) = launchSafe {
        val j = job ?: return@launchSafe
        transcriptions[stem] = Transcription(status = "running")
        api.startTranscription(j.id, stem, tuning)
        while (true) {
            delay(1500)
            val t = api.transcription(j.id, stem)
            if (t.status != "running") {
                transcriptions[stem] = t
                if (t.status == "error") error = t.error ?: "Trascrizione fallita"
                break
            }
        }
    }

    fun saveMidi(stem: String) = launchSafe {
        val j = job ?: return@launchSafe
        val t = transcriptions[stem] ?: return@launchSafe
        val midi = t.midi_file ?: return@launchSafe
        val tmp = File(ctx.cacheDir, midi)
        api.download(j.id, midi, tmp)
        val path = withContext(Dispatchers.IO) {
            Exporter.saveToDownloads(ctx, safeName("${j.title} - $stem") + ".mid", "audio/midi") { out ->
                tmp.inputStream().use { it.copyTo(out) }
            }
        }
        tmp.delete()
        message = "MIDI salvato in $path"
    }

    fun saveTab(stem: String) = launchSafe {
        val j = job ?: return@launchSafe
        val t = transcriptions[stem] ?: return@launchSafe
        val path = withContext(Dispatchers.IO) {
            Exporter.saveToDownloads(ctx, safeName("${j.title} - $stem") + ".txt", "text/plain") {
                it.write(("${j.title}\nTempo ${t.tempo} BPM · Accordatura ${t.tuning?.reversed()?.joinToString(" ")}\n\n" +
                        t.ascii_tab).toByteArray())
            }
        }
        message = "TAB salvata in $path"
    }

    // ------------------------------------------------------------ varie
    fun back() {
        mixer?.pause()
        pollJob?.cancel()
        screen = Screen.Home
    }

    fun saveServer(url: String, key: String) { settings.serverUrl = url; settings.apiKey = key }

    suspend fun testServer(): Boolean = api.health()

    private fun safeName(s: String) = s.replace(Regex("[^\\p{L}\\p{N} ._-]"), "").trim().take(80)

    private suspend fun guarded(block: suspend () -> Unit) {
        try { block() } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
            exportProgress = null
            if (screen is Screen.Processing) screen = Screen.Home
        }
    }

    /** Avvia una coroutine che mostra gli errori in un dialogo invece di far crashare l'app. */
    private fun launchSafe(block: suspend () -> Unit) {
        viewModelScope.launch { guarded(block) }
    }

    override fun onCleared() { mixer?.release() }
}
