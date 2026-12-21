package es.note10.mando

import android.media.MediaCodec
import android.media.MediaFormat
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.compose.runtime.mutableStateOf
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException

/**
 * Retorno de la llamada (1.0.0, 9-12-2026): la ventana de Teams del portátil, en pequeño, en el «Modo llamada», para
 * ver a quien habla justo debajo de la lente. El portátil (retorno.py, que arranca el puente con «retorno empezar»)
 * copia la ventana, la codifica en H.264 y la manda por adb a este enchufe; aquí solo se decodifica con MediaCodec
 * directamente a la superficie de la pantalla (sin copias ni CPU).
 *
 * Solo acepta conexiones de adb (uid 2000). Mensajes: 1 byte de tipo + 4 bytes de longitud (little-endian) + datos:
 * «E» estado (texto; vacío cuando hay imagen), «C» tamaño («640 360»), «V» un cuadro H.264 (Annex B).
 */
object Retorno {
    private const val TAG = "Retorno"
    const val NOMBRE = "note10mando_retorno"

    /** Lo que dice el portátil («Esperando la ventana de Teams…»); vacío cuando llega imagen. */
    val estado = mutableStateOf("")
    val hayImagen = mutableStateOf(false)

    private val principal = Handler(Looper.getMainLooper())
    @Volatile private var activo = false
    @Volatile private var superficie: Surface? = null
    @Volatile private var cliente: LocalSocket? = null
    private var hilo: Thread? = null

    /** Al abrir el «Modo llamada»: abre el enchufe y pide al puente que empiece a mandar. */
    @Synchronized fun empezar() {
        if (activo) return
        activo = true
        principal.post { estado.value = S.llConectando.t; hayImagen.value = false }
        hilo = Thread(::bucle, "retorno").apply { isDaemon = true; start() }
    }

    /** Al salir: el puente para retorno.py y aquí se cierra todo. */
    @Synchronized fun parar() {
        if (!activo) return
        activo = false
        Enlace.enviar("retorno parar")
        runCatching { cliente?.close() }
        runCatching { LocalSocket().use { it.connect(LocalSocketAddress(NOMBRE)) } }   // despierta a accept()
        hilo = null
    }

    fun superficie(s: Surface?) { superficie = s }

    /** El «Modo llamada» está abierto: al volver el enlace con el puente hay que pedirle otra vez que mande. */
    val abierto: Boolean get() = activo

    private fun bucle() {
        val servidor = try { LocalServerSocket(NOMBRE) } catch (e: IOException) {
            Log.e(TAG, "no pude abrir el enchufe: ${e.message}"); activo = false; return
        }
        try {
            if (!Enlace.enviar("retorno empezar")) principal.post { estado.value = S.llSinPortatil.t }
            while (activo) {
                val c = try { servidor.accept() } catch (e: IOException) { break }
                if (!activo) { c.close(); break }
                val uid = runCatching { c.peerCredentials.uid }.getOrDefault(-1)
                if (uid != 2000) { Log.w(TAG, "rechazado uid $uid"); c.close(); continue }
                cliente = c
                atender(c)
                cliente = null
                if (activo) principal.post { hayImagen.value = false }
            }
        } finally {
            runCatching { servidor.close() }
        }
    }

    private fun atender(c: LocalSocket) {
        var dec: MediaCodec? = null
        var conSuperficie: Surface? = null
        var ancho = 640; var alto = 360
        var pts = 0L
        var esperarClave = true
        var cuadros = 0
        val info = MediaCodec.BufferInfo()
        try {
            c.outputStream.write(0); c.outputStream.flush()   // prueba de que esta pantalla escucha
            val ent = DataInputStream(BufferedInputStream(c.inputStream, 1 shl 16))
            val cab = ByteArray(4)
            while (activo) {
                val tipo = ent.readUnsignedByte()
                ent.readFully(cab)
                val n = (cab[0].toInt() and 255) or ((cab[1].toInt() and 255) shl 8) or ((cab[2].toInt() and 255) shl 16) or ((cab[3].toInt() and 255) shl 24)
                if (n < 0 || n > (4 shl 20)) throw IOException("mensaje demasiado grande")
                val d = ByteArray(n); ent.readFully(d)
                when (tipo.toChar()) {
                    'E' -> { val t = String(d, Charsets.UTF_8); principal.post { estado.value = t } }
                    'C' -> String(d).split(' ').mapNotNull { it.toIntOrNull() }.takeIf { it.size == 2 }?.let {
                        if (it[0] != ancho || it[1] != alto) { ancho = it[0]; alto = it[1]; dec?.release(); dec = null }
                    }
                    'V' -> {
                        val sf = superficie
                        if (sf == null || !sf.isValid) { runCatching { dec?.release() }; dec = null; continue }
                        // si la superficie desaparece a mitad (girar la pantalla), se rehace el decodificador sin cortar
                        try {
                            if (dec == null || conSuperficie !== sf) {
                                runCatching { dec?.release() }
                                dec = null
                                dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also { m ->
                                    val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, ancho, alto)
                                    f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                                    m.configure(f, sf, null, 0)
                                    m.start()
                                }
                                conSuperficie = sf
                                esperarClave = true
                            }
                            if (esperarClave && !tieneSps(d)) continue   // un decodificador nuevo empieza por un cuadro clave
                            esperarClave = false
                            val m = dec!!
                            val i = m.dequeueInputBuffer(30_000)
                            if (i >= 0) {
                                m.getInputBuffer(i)!!.apply { clear(); put(d) }
                                m.queueInputBuffer(i, 0, d.size, pts, 0)
                                pts += 100_000
                            }
                            while (true) {
                                val o = m.dequeueOutputBuffer(info, 0)
                                if (o >= 0) { m.releaseOutputBuffer(o, true); if (cuadros++ == 0) principal.post { hayImagen.value = true } }
                                else if (o == MediaCodec.INFO_TRY_AGAIN_LATER) break
                            }
                        } catch (e: IllegalStateException) {   // CodecException incluida
                            Log.w(TAG, "decodificador: ${e.message}; lo rehago")
                            runCatching { dec?.release() }
                            dec = null
                            conSuperficie = null
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.i(TAG, "retorno cerrado: ${e.message} ($cuadros cuadros)")
        } finally {
            runCatching { dec?.stop() }
            runCatching { dec?.release() }
            runCatching { c.close() }
        }
    }

    /** ¿Lleva un SPS (NAL 7)? Así empieza cada cuadro clave que manda el portátil. */
    private fun tieneSps(d: ByteArray): Boolean {
        var i = 0
        while (i + 3 < d.size) {
            if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
                if ((d[i + 3].toInt() and 0x1F) == 7) return true
                i += 3
            } else i++
        }
        return false
    }
}
