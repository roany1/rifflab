import com.roanyromano.rifflab.core.*
import java.io.File

fun main(args: Array<String>) {
    File(args[0]).listFiles()!!.filter { it.name.endsWith(".wav") }.sortedBy { it.name }.forEach { f ->
        val (l, r) = WavReader(f).use { it.readAllPlanar() }.let { it[0] to it[1] }
        val t0 = System.currentTimeMillis()
        val rep = Effects.analyze(l, r, 44100, 120.0)
        val det = rep.effects.filter { it.detected == true && it.effect !in setOf("immagine stereo", "EQ / timbro", "noise gate") }
        val d = rep.effects.first { it.effect == "distorsione" }
        println("== ${f.name} [${System.currentTimeMillis() - t0} ms] gain=${d.params["gain_0_10"]} crest=${d.params["crest_db"]} slope=${d.params["decadimento_note_db_s"]}")
        det.forEach { e -> println("    ${e.effect}(${e.label}) c=${e.confidence} " + if (e.effect in setOf("delay","riverbero","chorus","tremolo","vibrato")) e.params.toString() else "") }
    }
}
