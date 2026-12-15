import com.roanyromano.rifflab.core.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

fun writeF32(path: String, a: FloatArray) {
    val b = ByteBuffer.allocate(a.size * 4).order(ByteOrder.LITTLE_ENDIAN); b.asFloatBuffer().put(a); File(path).writeBytes(b.array())
}
fun readF32s(path: String): FloatArray {
    val b = ByteBuffer.wrap(File(path).readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer(); return FloatArray(b.remaining()).also { b.get(it) }
}

class PyModel(val dir: String) : SegmentModel {
    override val sources = listOf("drums", "bass", "other", "vocals", "guitar", "piano")
    override val segment = 343980
    override fun run(mix: FloatArray, mag: FloatArray): Pair<FloatArray, FloatArray> {
        writeF32("$dir/seg_mix.f32", mix); writeF32("$dir/seg_mag.f32", mag)
        val p = ProcessBuilder("python3", "run_seg.py").directory(File(dir)).inheritIO().start(); check(p.waitFor() == 0)
        return readF32s("$dir/seg_spec.f32") to readF32s("$dir/seg_wave.f32")
    }
}

fun main(args: Array<String>) {
    val dir = args[0]
    val out = File("$dir/out").apply { mkdirs() }
    val files = WavReader(File("$dir/in.wav")).use { DemucsSeparator(PyModel(dir)).separate(it, out, { println("progress $it") }) }
    // confronto con il riferimento demucs
    val ref = readF32s("$dir/ref.npy.f32")   // [S][2][n]
    val n = ref.size / 12
    var err = 0.0; var peak = 0.0
    files.values.forEachIndexed { s, f ->
        val ch = WavReader(f).use { it.readAllPlanar() }
        for (c in 0 until 2) for (i in 0 until n) {
            err = maxOf(err, Math.abs(ch[c][i] - ref[(s * 2 + c) * n + i]).toDouble()); peak = maxOf(peak, Math.abs(ref[(s * 2 + c) * n + i]).toDouble())
        }
    }
    println("separazione Kotlin vs demucs apply_model: errore max %.2e (picco %.3f, quantizzazione PCM16 = %.1e)".format(err, peak, 1.0 / 32768))
}
