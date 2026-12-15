package com.roanyromano.rifflab.engine

import com.roanyromano.rifflab.data.*

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class ApiException(message: String) : IOException(message)

class ApiClient(private val settings: Settings) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        .build()
    private val jsonType = "application/json".toMediaType()

    private fun url(path: String) = settings.serverUrl + path

    private fun request(path: String) = Request.Builder().url(url(path)).apply {
        if (settings.apiKey.isNotEmpty()) header("X-API-Key", settings.apiKey)
    }

    private fun execute(req: Request): String {
        http.newCall(req).execute().use { r ->
            val body = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val detail = Regex("\"detail\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1)
                throw ApiException(detail ?: "Errore server ${r.code}")
            }
            return body
        }
    }

    suspend fun health(): Boolean = withContext(Dispatchers.IO) {
        runCatching { execute(request("/health").build()); true }.getOrDefault(false)
    }

    /** Upload in streaming: il file non viene caricato tutto in memoria. */
    suspend fun createJobFromUri(resolver: ContentResolver, uri: Uri): String = withContext(Dispatchers.IO) {
        val name = displayName(resolver, uri) ?: "brano.mp3"
        val type = (resolver.getType(uri) ?: "audio/mpeg").toMediaType()
        val body = object : RequestBody() {
            override fun contentType(): MediaType = type
            override fun writeTo(sink: BufferedSink) {
                resolver.openInputStream(uri)?.use { sink.writeAll(it.source()) }
                    ?: throw ApiException("Impossibile leggere il file")
            }
        }
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", name, body).build()
        AppJson.decodeFromString(CreatedJob.serializer(),
            execute(request("/jobs").post(multipart).build())).job_id
    }

    suspend fun createJobFromUrl(link: String): String = withContext(Dispatchers.IO) {
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("url", link).build()
        AppJson.decodeFromString(CreatedJob.serializer(),
            execute(request("/jobs").post(form).build())).job_id
    }

    suspend fun job(id: String): Job = withContext(Dispatchers.IO) {
        AppJson.decodeFromString(Job.serializer(), execute(request("/jobs/$id").build()))
    }

    suspend fun startTranscription(id: String, stem: String, tuning: String): Unit = withContext(Dispatchers.IO) {
        val payload = buildJsonObject { put("stem", stem); put("tuning", tuning) }.toString()
        execute(request("/jobs/$id/transcribe").post(payload.toRequestBody(jsonType)).build())
    }

    suspend fun transcription(id: String, stem: String): Transcription = withContext(Dispatchers.IO) {
        AppJson.decodeFromString(Transcription.serializer(),
            execute(request("/jobs/$id/transcriptions/$stem").build()))
    }

    suspend fun serverMix(id: String, gains: Map<String, Float>, format: String): String =
        withContext(Dispatchers.IO) {
            val payload = buildJsonObject {
                putJsonObject("gains") { gains.forEach { (k, v) -> put(k, v) } }
                put("format", format)
            }.toString()
            AppJson.decodeFromString(MixResult.serializer(),
                execute(request("/jobs/$id/mix").post(payload.toRequestBody(jsonType)).build())).file
        }

    /** Scarica un file del job su disco, con callback di avanzamento 0..1. */
    suspend fun download(id: String, name: String, dest: File, onProgress: (Float) -> Unit = {}) =
        withContext(Dispatchers.IO) {
            http.newCall(request("/jobs/$id/files/$name").build()).execute().use { r ->
                if (!r.isSuccessful) throw ApiException("Download di $name fallito (${r.code})")
                val body = r.body ?: throw ApiException("Risposta vuota")
                val total = body.contentLength().takeIf { it > 0 } ?: -1L
                val tmp = File(dest.parentFile, dest.name + ".part")
                tmp.outputStream().use { out ->
                    body.byteStream().use { inp ->
                        val buf = ByteArray(1 shl 16)
                        var done = 0L
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0) onProgress(done.toFloat() / total)
                        }
                    }
                }
                if (!tmp.renameTo(dest)) throw ApiException("Impossibile salvare $name")
            }
        }

    private fun displayName(resolver: ContentResolver, uri: Uri): String? =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
}
