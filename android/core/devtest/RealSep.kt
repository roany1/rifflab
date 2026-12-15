import com.roanyromano.rifflab.core.*
import java.io.File
fun main() {
    val out = File("/tmp/real/out").apply { mkdirs() }
    val t = System.currentTimeMillis()
    WavReader(File("/tmp/sep/in.wav")).use { DemucsSeparator(PyModel("/tmp/sep")).separate(it, out) }
    println("separazione in ${(System.currentTimeMillis() - t) / 1000} s")
}
