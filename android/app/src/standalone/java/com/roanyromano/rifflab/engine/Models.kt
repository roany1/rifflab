package com.roanyromano.rifflab.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import com.roanyromano.rifflab.core.BasicPitch
import com.roanyromano.rifflab.core.SegmentModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Scarica (una volta) e verifica il modello Demucs convertito in ONNX, pubblicato nella Release model-v1. */
class ModelManager(context: Context) {
    val file = File(context.filesDir, "models/htdemucs_6s.onnx")

    companion object {
        const val URL = "https://github.com/roany1/rifflab/releases/download/model-v1/htdemucs_6s.onnx"
        const val SHA256 = "ed197a0d613c4734f1aeb893d69df6a37660ad8863b73a0cd6f9820094b87908"
        const val SIZE = 114_560_299L
        val SOURCES = listOf("drums", "bass", "other", "vocals", "guitar", "piano")
        const val SEGMENT = 343_980
    }

    fun ready() = file.exists() && file.length() == SIZE

    suspend fun ensure(progress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        if (ready()) return@withContext
        file.parentFile!!.mkdirs()
        val http = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
        val tmp = File(file.path + ".part")
        val md = MessageDigest.getInstance("SHA-256")
        http.newCall(Request.Builder().url(URL).build()).execute().use { r ->
            if (!r.isSuccessful) throw UserError("Download del modello fallito (HTTP ${r.code}). Serve una connessione a internet solo questa volta.")
            val body = r.body!!
            val total = body.contentLength().takeIf { it > 0 } ?: SIZE
            tmp.outputStream().use { out ->
                body.byteStream().use { inp ->
                    val buf = ByteArray(1 shl 16); var done = 0L
                    while (true) {
                        val n = inp.read(buf); if (n < 0) break
                        out.write(buf, 0, n); md.update(buf, 0, n); done += n
                        progress(done.toFloat() / total)
                    }
                }
            }
        }
        val hex = md.digest().joinToString("") { "%02x".format(it) }
        if (hex != SHA256) { tmp.delete(); throw UserError("Il modello scaricato è corrotto (checksum diverso). Riprova.") }
        if (!tmp.renameTo(file)) throw UserError("Impossibile salvare il modello")
    }
}

private fun sessionOptions() = OrtSession.SessionOptions().apply {
    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
    setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
    // meno memoria di picco: niente arena che cresce tra un segmento e l'altro
    setCPUArenaAllocator(false)
    setMemoryPatternOptimization(false)
}

/** Parte neurale di HTDemucs (STFT esclusa) eseguita con ONNX Runtime. */
class OrtDemucs(modelFile: File) : SegmentModel, Closeable {
    private val env = OrtEnvironment.getEnvironment()
    private val session = env.createSession(modelFile.path, sessionOptions())
    override val sources = ModelManager.SOURCES
    override val segment = ModelManager.SEGMENT

    override fun run(mix: FloatArray, mag: FloatArray): Pair<FloatArray, FloatArray> {
        val frames = (mag.size / 4 / 2048).toLong()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(mix), longArrayOf(1, 2, segment.toLong())).use { m ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(mag), longArrayOf(1, 4, 2048, frames)).use { g ->
                session.run(mapOf("mix" to m, "mag" to g)).use { res ->
                    val spec = (res.get(0) as OnnxTensor).floatBuffer
                    val wave = (res.get(1) as OnnxTensor).floatBuffer
                    return FloatArray(spec.remaining()).also { spec.get(it) } to FloatArray(wave.remaining()).also { wave.get(it) }
                }
            }
        }
    }

    override fun close() = session.close()
}

/** Rete di Basic Pitch (nmp.onnx, Apache-2.0) inclusa negli asset dell'app. */
class OrtBasicPitch(context: Context) : Closeable {
    private val env = OrtEnvironment.getEnvironment()
    private val session = env.createSession(context.assets.open("basic_pitch_nmp.onnx").readBytes(), sessionOptions())

    /** Ritorna (note, onset) già ricuciti: [frame][88]. */
    fun infer(audio22k: FloatArray, progress: (Float) -> Unit): Pair<Array<FloatArray>, Array<FloatArray>> {
        val wins = BasicPitch.windows(audio22k)
        val notes = ArrayList<Array<FloatArray>>(); val onsets = ArrayList<Array<FloatArray>>()
        wins.forEachIndexed { i, w ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(w), longArrayOf(1, BasicPitch.AUDIO_N_SAMPLES.toLong(), 1)).use { x ->
                session.run(mapOf("serving_default_input_2:0" to x),
                    setOf("StatefulPartitionedCall:1", "StatefulPartitionedCall:2")).use { r ->
                    @Suppress("UNCHECKED_CAST")
                    val n = (r.get("StatefulPartitionedCall:1").get().value as Array<Array<FloatArray>>)[0]
                    @Suppress("UNCHECKED_CAST")
                    val o = (r.get("StatefulPartitionedCall:2").get().value as Array<Array<FloatArray>>)[0]
                    notes.add(n); onsets.add(o)
                }
            }
            progress((i + 1).toFloat() / wins.size)
        }
        return BasicPitch.unwrap(notes, audio22k.size) to BasicPitch.unwrap(onsets, audio22k.size)
    }

    override fun close() = session.close()
}
