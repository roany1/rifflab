import com.roanyromano.rifflab.core.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
fun rf(p: String): FloatArray { val b = ByteBuffer.wrap(File(p).readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer(); return FloatArray(b.remaining()).also { b.get(it) } }
fun main() {
    val note = rf("/tmp/fx/bp_note.f32"); val onset = rf("/tmp/fx/bp_onset.f32")
    val n = note.size / 88
    val fr = Array(n) { t -> FloatArray(88) { note[t * 88 + it] } }; val on = Array(n) { t -> FloatArray(88) { onset[t * 88 + it] } }
    val raw = BasicPitch.notes(fr, on, minFreq = 70.0, maxFreq = 1400.0)
    val notes = BasicPitch.toNotes(raw, n).map { Triple(Math.round(it.start * 1e4) / 1e4, Math.round(it.end * 1e4) / 1e4, it.pitch) }.sortedWith(compareBy({ it.first }, { it.second }, { it.third }))
    val py = File("/tmp/fx/bp_notes.json").readText().removePrefix("[[").removeSuffix("]]").split("], [").map { val p = it.split(", "); Triple(p[0].toDouble(), p[1].toDouble(), p[2].toInt()) }
    var same = 0
    for (i in notes.indices) if (i < py.size && Math.abs(notes[i].first - py[i].first) < 1e-3 && Math.abs(notes[i].second - py[i].second) < 1e-3 && notes[i].third == py[i].third) same++
    println("note Kotlin ${notes.size}, Python ${py.size}, identiche $same")
    println("finestre per ${rf("/tmp/fx/bp_audio22.f32").size} campioni: ${BasicPitch.windows(rf("/tmp/fx/bp_audio22.f32")).size}, frame attesi $n")
    // TAB + alphaTex + MIDI dalle note
    val b = Dsp.beatTrack(rf("/tmp/fx/bp_audio22.f32"), 22050)
    println("tempo stimato %.1f BPM, beat %d".format(b.tempo, b.times.size))
    val tun = Tab.TUNINGS.getValue(Tab.autoTuning(BasicPitch.toNotes(raw, n)))
    val ev = Tab.assignFrets(Tab.quantize(BasicPitch.toNotes(raw, n), b.times, b.tempo), tun)
    File("/tmp/fx/kt.tex").writeText(Tab.toAlphaTex(ev, tun, b.tempo, "Prova", "Chitarra", true))
    File("/tmp/fx/kt.mid").writeBytes(Midi.write(BasicPitch.toNotes(raw, n), b.tempo, 29))
    println(Tab.toAscii(ev, tun).lines().take(6).joinToString("\n"))
}
