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
import com.roanyromano.rifflab.data.Job
import com.roanyromano.rifflab.data.RecentSong
import com.roanyromano.rifflab.data.Settings
import com.roanyromano.rifflab.data.Transcription
import com.roanyromano.rifflab.engine.Source
import com.roanyromano.rifflab.engine.UserError
import com.roanyromano.rifflab.engine.createEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlinx.coroutines.Job as CJob

sealed interface Screen {
    data object Home : Screen
    data object Processing : Screen
    data class Song(val jobId: String) : Screen
}

/** Modalità chitarre nel mixer quando lo stem è diviso in SX / centro / DX. */
enum class GuitarMode { ALL, SPLIT }

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Application get() = getApplication()
    val settings = Settings(app)
    val engine = createEngine(app, settings)

    var screen by mutableStateOf<Screen>(Screen.Home); private set
    var job by mutableStateOf<Job?>(null); private set
    var stage by mutableStateOf(""); private set
    var progress by mutableStateOf(0f); private set
    var error by mutableStateOf<String?>(null)
    var message by mutableStateOf<String?>(null)
    var recent by mutableStateOf(settings.recent); private set
    /** true quando l'utente deve configurare il server prima di continuare. */
    var askServer by mutableStateOf(false)

    var mixer by mutableStateOf<StemMixer?>(null); private set
    var guitarMode by mutableStateOf(GuitarMode.ALL); private set
    var mixerTick by mutableStateOf(0); private set
    var exportProgress by mutableStateOf<Float?>(null); private set

    val transcriptions = mutableStateMapOf<String, Transcription>()
    private var stemFiles: Map<String, File> = emptyMap()
    private var work: CJob? = null

    init {
        if (engine.needsServer && settings.serverUrl.isBlank()) askServer = true
    }

    // ------------------------------------------------------------ invio brano
    fun submitUri(uri: Uri) = start(Source.FileUri(uri))

    fun submitUrl(link: String) {
        val clean = Regex("https?://\\S+").find(link)?.value
        if (clean == null) { error = "Link non valido"; return }
        start(Source.Link(clean))
    }

    private fun start(source: Source) {
        if (engine.needsServer && settings.serverUrl.isBlank()) { askServer = true; return }
        startWork { engine.process(source, ::onProgress) }
    }

    fun open(song: RecentSong) = startWork { engine.open(song.id, ::onProgress) }

    private fun onProgress(s: String, p: Float) { stage = s; progress = p }

    private fun startWork(block: suspend () -> Job) {
        work?.cancel()
        stage = "Preparo…"; progress = 0f
        screen = Screen.Processing
        work = launchSafe {
            val j = block()
            settings.remember(RecentSong(j.id, j.title)); recent = settings.recent
            loadSong(j)
        }
    }

    fun cancel() { work?.cancel(); screen = Screen.Home }

    private suspend fun loadSong(j: Job) {
        job = j
        val dir = engine.stemDir(j.id)
        val files = LinkedHashMap<String, File>()
        for (s in j.stems) files[s.name] = File(dir, s.file)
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

    fun exportLocal(onlyLoop: Boolean) {
        launchSafe {
            val m = mixer ?: return@launchSafe
            val j = job ?: return@launchSafe
            val active = m.tracks.filter { m.gainOf(it) > 0f }.joinToString("+") { it.name.replace("guitar_", "g") }
            val ls = m.loopStart; val le = m.loopEnd
            val range = if (onlyLoop && ls != null && le != null) ls until le else null
            exportProgress = 0f
            val path = withContext(Dispatchers.IO) {
                Exporter.exportMix(ctx, m, stemFiles, safeName("${j.title} - $active"), range) { exportProgress = it }
            }
            exportProgress = null
            message = "Salvato in $path"
        }
    }

    fun exportMp3() {
        launchSafe {
            val m = mixer ?: return@launchSafe
            val j = job ?: return@launchSafe
            exportProgress = 0f
            val tmp = engine.mp3Mix(j, m.gains()) { exportProgress = it }
            val path = withContext(Dispatchers.IO) {
                Exporter.saveAudioFile(ctx, tmp, safeName("${j.title} - mix") + ".mp3", "audio/mpeg")
            }
            tmp.delete()
            exportProgress = null
            message = "Salvato in $path"
        }
    }

    // ------------------------------------------------------------ trascrizione
    fun transcribe(stem: String, tuning: String) {
        launchSafe {
            val j = job ?: return@launchSafe
            transcriptions[stem] = Transcription(status = "running")
            try {
                transcriptions[stem] = engine.transcribe(j, stem, tuning)
            } catch (e: Exception) {
                transcriptions.remove(stem); throw e
            }
        }
    }

    fun saveMidi(stem: String) {
        launchSafe {
            val j = job ?: return@launchSafe
            val t = transcriptions[stem] ?: return@launchSafe
            val f = engine.midiFile(j, t)
            val path = withContext(Dispatchers.IO) {
                Exporter.saveToDownloads(ctx, safeName("${j.title} - $stem") + ".mid", "audio/midi") { out ->
                    f.inputStream().use { it.copyTo(out) }
                }
            }
            message = "MIDI salvato in $path"
        }
    }

    fun saveTab(stem: String) {
        launchSafe {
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
    }

    // ------------------------------------------------------------ varie
    fun back() {
        mixer?.pause()
        if (screen is Screen.Processing) work?.cancel()
        screen = Screen.Home
    }

    fun saveServer(url: String, key: String) {
        val u = url.trim().let { if (it.isNotEmpty() && !it.startsWith("http")) "http://$it" else it }
        settings.serverUrl = u; settings.apiKey = key
    }

    suspend fun engineStatus(): String = engine.status()

    private fun safeName(s: String) = s.replace(Regex("[^\\p{L}\\p{N} ._-]"), "").trim().take(80)

    /** Avvia una coroutine che mostra gli errori in un dialogo invece di far crashare l'app. */
    private fun launchSafe(block: suspend () -> Unit): CJob = viewModelScope.launch {
        try { block() } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: OutOfMemoryError) {
            error = "Memoria insufficiente per questo brano. Prova con un brano più corto."
            exportProgress = null
            if (screen is Screen.Processing) screen = Screen.Home
        } catch (e: Exception) {
            error = if (e is UserError) e.message else (e.message ?: e.javaClass.simpleName)
            exportProgress = null
            if (screen is Screen.Processing) screen = Screen.Home
        }
    }

    override fun onCleared() { mixer?.release() }
}
