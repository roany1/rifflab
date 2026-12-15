package com.roanyromano.rifflab.engine

import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.Request as OkRequest
import org.schabi.newpipe.extractor.downloader.Request as NpRequest
import org.schabi.newpipe.extractor.downloader.Response as NpResponse

/**
 * Audio da un link (YouTube e altri servizi) con NewPipeExtractor, direttamente sul telefono.
 * Nota: i Termini di servizio di YouTube vietano di scaricare contenuti senza autorizzazione;
 * va usato solo per brani di cui si hanno i diritti. YouTube cambia spesso: se smette di
 * funzionare va aggiornata la versione di NewPipeExtractor.
 */
object YouTube {
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"
    private val http = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
    @Volatile private var initialized = false

    private class OkDownloader(private val client: OkHttpClient) : Downloader() {
        override fun execute(request: NpRequest): NpResponse {
            val method = request.httpMethod()
            val data = request.dataToSend()
            val body = when {
                data != null -> data.toRequestBody()
                method == "POST" || method == "PUT" -> ByteArray(0).toRequestBody()
                else -> null
            }
            val b = OkRequest.Builder().url(request.url()).method(method, body).header("User-Agent", UA)
            request.headers().forEach { (k, values) -> b.removeHeader(k); values.forEach { b.addHeader(k, it) } }
            client.newCall(b.build()).execute().use { r ->
                if (r.code == 429) throw ReCaptchaException("reCaptcha richiesto", request.url())
                return NpResponse(r.code, r.message, r.headers.toMultimap(), r.body?.string(), r.request.url.toString())
            }
        }
    }

    /** Scarica la traccia audio migliore e ritorna (file, titolo). */
    fun download(url: String, outDir: File, progress: (Float) -> Unit): Pair<File, String> {
        if (!initialized) synchronized(this) { if (!initialized) { NewPipe.init(OkDownloader(http)); initialized = true } }
        val info = try { StreamInfo.getInfo(url) } catch (e: Exception) {
            throw UserError("Link non riconosciuto o non accessibile: ${e.message ?: e.javaClass.simpleName}")
        }
        if (info.duration > 15 * 60) throw UserError("Brano troppo lungo (massimo 15 minuti)")
        val stream = info.audioStreams
            .filter { it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
            .maxByOrNull { (if (it.format == MediaFormat.M4A) 1_000_000 else 0) + it.averageBitrate }
            ?: throw UserError("Nessuna traccia audio scaricabile per questo link")
        val ext = stream.format?.suffix ?: "m4a"
        val out = File(outDir, "source.$ext")
        // a blocchi con l'header Range: i server video limitano la velocità dei download in un colpo solo
        val chunk = 2L shl 20
        var pos = 0L; var total = -1L
        out.outputStream().use { o ->
            while (total < 0 || pos < total) {
                val req = OkRequest.Builder().url(stream.content).header("User-Agent", UA)
                    .header("Range", "bytes=$pos-${pos + chunk - 1}").build()
                http.newCall(req).execute().use { r ->
                    if (r.code != 206 && r.code != 200) throw UserError("Download dell'audio fallito (HTTP ${r.code})")
                    val bytes = r.body!!.bytes()
                    if (total < 0) total = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
                        ?: if (r.code == 200) bytes.size.toLong() else Long.MAX_VALUE
                    o.write(bytes); pos += bytes.size
                    if (bytes.isEmpty() || r.code == 200) total = pos
                }
                progress(if (total in 1 until Long.MAX_VALUE) (pos.toFloat() / total) else 0f)
            }
        }
        return out to info.name
    }
}
