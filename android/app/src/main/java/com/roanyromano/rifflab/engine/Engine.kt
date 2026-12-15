package com.roanyromano.rifflab.engine

import android.net.Uri
import com.roanyromano.rifflab.data.Job
import com.roanyromano.rifflab.data.Transcription
import java.io.File

sealed interface Source {
    data class FileUri(val uri: Uri) : Source
    data class Link(val url: String) : Source
}

/**
 * Motore di elaborazione. Due implementazioni con la stessa interfaccia:
 *  - ServerEngine (app "RiffLab Server"): separazione e analisi su un server
 *  - LocalEngine (app "RiffLab"): tutto sul telefono con ONNX Runtime
 * Al termine gli stem sono sempre file WAV PCM16 locali in [stemDir].
 */
interface Engine {
    /** true se serve un server configurato (mostra le impostazioni del server). */
    val needsServer: Boolean
    /** true se l'esportazione MP3 è disponibile (fatta dal server). */
    val canExportMp3: Boolean

    suspend fun process(source: Source, progress: (stage: String, fraction: Float) -> Unit): Job
    /** Riapre un brano recente (dal disco o dal server). */
    suspend fun open(id: String, progress: (stage: String, fraction: Float) -> Unit): Job
    fun stemDir(id: String): File

    suspend fun transcribe(job: Job, stem: String, tuning: String): Transcription
    suspend fun midiFile(job: Job, t: Transcription): File
    suspend fun mp3Mix(job: Job, gains: Map<String, Float>, progress: (Float) -> Unit): File

    /** Descrizione dello stato (server raggiungibile, modello scaricato…) per il dialogo impostazioni. */
    suspend fun status(): String
}

/** Errore con un messaggio già pensato per l'utente. */
class UserError(message: String) : Exception(message)
