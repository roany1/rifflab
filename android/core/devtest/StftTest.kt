import com.roanyromano.rifflab.core.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

fun readF32(path: String): FloatArray {
    val b = ByteBuffer.wrap(File(path).readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    return FloatArray(b.remaining()).also { b.get(it) }
}

fun main(args: Array<String>) {
    val dir = args[0]
    val L = 343980; val B = 2048; val T = 336
    val mix = readF32("$dir/mix.f32"); val mag = readF32("$dir/mag.f32")
    val st = DemucsStft()
    var err = 0.0; var ref = 0.0
    for (c in 0 until 2) {
        val x = mix.copyOfRange(c * L, (c + 1) * L)
        val (re, im) = st.spec(x)
        for (i in 0 until B * T) {
            err = maxOf(err, Math.abs(re[i] - mag[(2 * c) * B * T + i]).toDouble(), Math.abs(im[i] - mag[(2 * c + 1) * B * T + i]).toDouble())
            ref = maxOf(ref, Math.abs(mag[(2 * c) * B * T + i]).toDouble())
        }
    }
    println("STFT  errore max %.3e (valore max %.3f)".format(err, ref))
    val spec0 = readF32("$dir/spec0.f32"); val is0 = readF32("$dir/ispec0.f32")
    err = 0.0; ref = 0.0
    for (c in 0 until 2) {
        val re = spec0.copyOfRange((2 * c) * B * T, (2 * c + 1) * B * T)
        val im = spec0.copyOfRange((2 * c + 1) * B * T, (2 * c + 2) * B * T)
        val y = st.ispec(re, im, T, L)
        for (i in 0 until L) { err = maxOf(err, Math.abs(y[i] - is0[c * L + i]).toDouble()); ref = maxOf(ref, Math.abs(is0[c * L + i]).toDouble()) }
    }
    println("iSTFT errore max %.3e (valore max %.3f)".format(err, ref))
}
