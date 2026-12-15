package com.roanyromano.rifflab

import android.net.Uri
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.roanyromano.rifflab.core.WavReader
import com.roanyromano.rifflab.engine.LocalEngine
import com.roanyromano.rifflab.engine.Source
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Prova end-to-end del motore locale su un dispositivo/emulatore Android:
 * MP3 (MediaCodec) -> download e verifica modello -> Demucs (ONNX Runtime) -> split chitarre
 * -> tempo/tonalità -> effetti -> trascrizione Basic Pitch -> TAB/alphaTex/MIDI.
 */
@RunWith(AndroidJUnit4::class)
class LocalEngineTest {
    private fun log(msg: String) = Log.i("RiffLabTest", msg)

    @Test
    fun fullPipeline(): Unit = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val mp3 = File(ctx.cacheDir, "test_riff.mp3")
        inst.context.assets.open("test_riff.mp3").use { i -> mp3.outputStream().use { i.copyTo(it) } }

        val engine = LocalEngine(ctx)
        var lastStage = ""; var lastPct = -1
        val t0 = System.currentTimeMillis()
        val job = engine.process(Source.FileUri(Uri.fromFile(mp3))) { stage, p ->
            val pct = (p * 100).toInt()
            if (stage != lastStage || pct / 5 != lastPct / 5) {
                val rt = Runtime.getRuntime()
                log("stage %d%% %s (%d s) heap=%d MB nativo=%d MB".format(pct, stage, (System.currentTimeMillis() - t0) / 1000,
                    (rt.totalMemory() - rt.freeMemory()) shr 20, android.os.Debug.getNativeHeapAllocatedSize() shr 20))
                lastStage = stage; lastPct = pct
            }
        }
        log("elaborazione completata in ${(System.currentTimeMillis() - t0) / 1000} s")
        log("tempo=${job.tempo} key=${job.key} split=${job.guitar_split} durata=${job.duration_s}")

        val dir = engine.stemDir(job.id)
        for (s in job.stems) {
            val f = File(dir, s.file)
            assertTrue("manca ${s.file}", f.exists())
            val frames = WavReader(f).use { it.frames }
            val (l, r) = WavReader(f).use { it.readAllPlanar() }.let { it[0] to it[1] }
            var e = 0.0; for (i in l.indices) e += l[i].toDouble() * l[i] + r[i].toDouble() * r[i]
            log("stem ${s.name}: ${frames / 44100.0} s, energia %.1f, quota=${s.energy_share}".format(e))
            assertEquals("durata stem ${s.name}", job.duration_s, frames / 44100.0, 0.05)
        }
        assertTrue("servono i 6 stem di Demucs", job.stems.count { it.group != "guitar_part" } == 6)
        for ((name, rep) in job.effects) {
            log("effetti $name: " + rep.effects.filter { it.detected == true }.joinToString { "${it.effect}(${it.label})" })
            log("catena $name: " + rep.chain.joinToString(" → ") { "${it.blocco}: ${it.impostazioni}" })
        }
        assertTrue("analisi effetti mancante", "guitar" in job.effects)

        val t1 = System.currentTimeMillis()
        val tr = engine.transcribe(job, "guitar", "auto")
        log("trascrizione in ${(System.currentTimeMillis() - t1) / 1000} s: ${tr.n_notes} note, accordatura ${tr.tuning}")
        log("TAB:\n" + tr.ascii_tab.lines().take(6).joinToString("\n"))
        assertTrue("nessuna nota trascritta", tr.n_notes > 0)
        assertTrue("alphaTex vuoto", tr.alphatex.contains("\\tuning"))
        assertTrue("MIDI mancante", engine.midiFile(job, tr).length() > 20)

        // riapertura dal disco (brani recenti)
        val again = engine.open(job.id) { _, _ -> }
        assertEquals(job.stems.size, again.stems.size)
        log("OK")
        Unit
    }
}
