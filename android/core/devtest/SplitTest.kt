import com.roanyromano.rifflab.core.*
import java.io.File
fun main(args: Array<String>) {
    val ch = WavReader(File("/tmp/fx/split_in.wav")).use { it.readAllPlanar() }
    val t = System.currentTimeMillis()
    val (cl, cr) = GuitarSplit.center(ch[0], ch[1])
    println("split ${ch[0].size / 44100.0} s in ${System.currentTimeMillis() - t} ms")
    val b = java.nio.ByteBuffer.allocate(cl.size * 8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    cl.forEach { b.putFloat(it) }; cr.forEach { b.putFloat(it) }
    File("/tmp/fx/kt_center.f32").writeBytes(b.array())
}
