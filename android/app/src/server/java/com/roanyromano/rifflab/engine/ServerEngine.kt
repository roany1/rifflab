package com.roanyromano.rifflab.engine

import android.content.Context
import com.roanyromano.rifflab.data.Job
import com.roanyromano.rifflab.data.Settings
import com.roanyromano.rifflab.data.Transcription
import kotlinx.coroutines.delay
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** Motore dell'app "RiffLab Server": tutto il lavoro pesante lo fa il server Python. */
class ServerEngine(private val context: Context, private val settings: Settings) : Engine {
    private val api = ApiClient(settings)
    override val needsServer = true
    override val canExportMp3 = true

    override fun stemDir(id: String) = File(context.filesDir, "jobs/$id").apply { mkdirs() }

    /** Traduce gli errori di rete in istruzioni comprensibili. */
    private suspend fun <T> friendly(block: suspend () -> T): T {
        if (settings.serverUrl.isBlank()) throw UserError(
            "Imposta prima l'indirizzo del server (ingranaggio in alto), es. http://192.168.1.20:8000.")
        try {
            return block()
        } catch (e: ConnectException) {
            throw UserError(unreachable())
        } catch (e: SocketTimeoutException) {
            throw UserError(unreachable())
        } catch (e: UnknownHostException) {
            throw UserError("Indirizzo del server non valido: ${settings.serverUrl}")
        } catch (e: IOException) {
            if (e is ApiException) throw UserError(e.message ?: "Errore del server")
            throw UserError("Errore di rete: ${e.message}")
        }
    }

    private fun unreachable() = "Server non raggiungibile a ${settings.serverUrl}.\n\n" +
        "• Il server è acceso? (uvicorn app.main:app --host 0.0.0.0 --port 8000)\n" +
        "• Telefono e computer sono sulla stessa rete Wi-Fi o hotspot?\n" +
        "• L'indirizzo è quello del computer (ipconfig / ipconfig getifaddr en0)?\n" +
        "• Su Windows: il firewall consente la porta 8000?"

    override suspend fun process(source: Source, progress: (String, Float) -> Unit): Job = friendly {
        progress(if (source is Source.FileUri) "Carico il file sul server" else "Invio il link", 0f)
        val id = when (source) {
            is Source.FileUri -> api.createJobFromUri(context.contentResolver, source.uri)
            is Source.Link -> api.createJobFromUrl(source.url)
        }
        follow(id, progress)
    }

    override suspend fun open(id: String, progress: (String, Float) -> Unit): Job = friendly { follow(id, progress) }

    private suspend fun follow(id: String, progress: (String, Float) -> Unit): Job {
        while (true) {
            val j = api.job(id)
            progress(j.stage, j.progress.toFloat() * 0.9f)
            when (j.status) {
                "done" -> {
                    val dir = stemDir(j.id)
                    j.stems.forEachIndexed { i, s ->
                        val f = File(dir, s.file)
                        if (!f.exists()) api.download(j.id, s.file, f) { p ->
                            progress("Scarico ${s.label}", 0.9f + 0.1f * (i + p) / j.stems.size)
                        }
                    }
                    return j
                }
                "error" -> throw UserError(j.error ?: "Elaborazione fallita sul server")
            }
            delay(2000)
        }
    }

    override suspend fun transcribe(job: Job, stem: String, tuning: String): Transcription = friendly {
        api.startTranscription(job.id, stem, tuning)
        var t: Transcription
        do { delay(1500); t = api.transcription(job.id, stem) } while (t.status == "running")
        if (t.status == "error") throw UserError(t.error ?: "Trascrizione fallita")
        t
    }

    override suspend fun midiFile(job: Job, t: Transcription): File = friendly {
        val name = t.midi_file ?: throw UserError("MIDI non disponibile")
        File(context.cacheDir, name).also { api.download(job.id, name, it) }
    }

    override suspend fun mp3Mix(job: Job, gains: Map<String, Float>, progress: (Float) -> Unit): File = friendly {
        val name = api.serverMix(job.id, gains, "mp3")
        File(context.cacheDir, name).also { api.download(job.id, name, it, progress) }
    }

    override suspend fun status(): String =
        if (settings.serverUrl.isBlank()) "Nessun server impostato."
        else if (api.health()) "✓ Server raggiungibile" else "✗ " + unreachable()
}

fun createEngine(context: Context, settings: Settings): Engine = ServerEngine(context, settings)
