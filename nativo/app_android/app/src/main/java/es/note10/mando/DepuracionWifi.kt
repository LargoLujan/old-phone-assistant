package es.note10.mando

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log

/**
 * 1.0.3: reconexión con el portátil sin cable tras reiniciar el móvil.
 *
 * Pensado para un móvil con el puerto USB-C roto. La depuración por WiFi de siempre (puerto 5555, la que usan el asistente y el
 * puente) se apaga cada vez que el móvil se reinicia, y sin cable no se podía volver a abrir. Al arrancar el móvil
 * (tras desbloquearlo la primera vez), la app enciende la «Depuración inalámbrica» de Android; el puente del portátil
 * la ve en la red, se conecta (el portátil ya es de confianza: sin código) y vuelve a abrir el 5555.
 *
 * Necesita el permiso WRITE_SECURE_SETTINGS, que solo se da por adb (`pm grant`), una vez; sin él no hace nada.
 * Solo toca el ajuste «adb_wifi_enabled».
 *
 * 1.0.4, tras probar un reinicio de verdad (según el registro del móvil): al arrancar sin WiFi todavía, Android la apaga
 * («Not connected to any wireless network»); en una red que no es de confianza, al encenderla Android pregunta en la
 * pantalla y la deja apagada hasta que se pulse «Permitir» (entonces la enciende él). Y Samsung retrasó 11 min el
 * reintento programado. Así que ahora todo va en una sola tarea, que no toca nada si ya está encendida y, si no, la
 * enciende como mucho 5 veces cada vez más espaciadas (cada vez puede hacer preguntar a Android).
 * (La 1.0.4 esperaba al WiFi mirando WifiInfo.networkId, pero Android se lo esconde a las apps sin permiso de ubicación
 * y siempre daba «sin WiFi»: no la encendía nunca. Quitado en la 1.0.5.)
 */
object DepuracionWifi {
    private const val TAG = "DepuracionWifi"
    private const val TRABAJO = 7301
    private const val AJUSTE = "adb_wifi_enabled"
    private const val PLAZO_MS = 8 * 60_000L     // dentro del límite de 10 min de una tarea
    /** Cuándo se enciende, en segundos desde que empieza la tarea, mientras siga apagada: cada encendido en una red que
     *  no es de confianza hace preguntar a Android, así que pocos y cada vez más espaciados. */
    private val ENCENDIDOS_S = longArrayOf(0, 20, 60, 180, 360)

    fun puede(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    fun programar(ctx: Context, retrasoMs: Long) {
        if (!puede(ctx)) { Log.i(TAG, "sin WRITE_SECURE_SETTINGS: no se enciende la depuración inalámbrica"); return }
        val info = JobInfo.Builder(TRABAJO, ComponentName(ctx, DepuracionWifiJob::class.java))
            .setMinimumLatency(retrasoMs)
            .setOverrideDeadline(retrasoMs + 10_000)
            .build()
        val r = ctx.getSystemService(JobScheduler::class.java).schedule(info)
        Log.i(TAG, "programada en ${retrasoMs / 1000} s (resultado $r)")
    }

    private fun encendida(ctx: Context) = Settings.Global.getInt(ctx.contentResolver, AJUSTE, 0) == 1

    /** El trabajo de la tarea; devuelve cómo acabó (para el registro). Si Android la apaga (aún sin WiFi) o pregunta
     *  (red que no es de confianza: al pulsar «Permitir» la enciende él), se espera y se vuelve a intentar. */
    fun asegurar(ctx: Context, parar: () -> Boolean): String {
        val inicio = SystemClock.elapsedRealtime()
        var encendidos = 0
        while (!parar() && SystemClock.elapsedRealtime() - inicio < PLAZO_MS) {
            if (encendida(ctx)) return if (encendidos == 0) "ya estaba encendida" else "ENCENDIDA"
            val s = (SystemClock.elapsedRealtime() - inicio) / 1000
            if (encendidos < ENCENDIDOS_S.size && s >= ENCENDIDOS_S[encendidos]) {
                try {
                    Settings.Global.putInt(ctx.contentResolver, AJUSTE, 1)
                } catch (e: Exception) {
                    return "no se pudo cambiar el ajuste: ${e.message}"
                }
                encendidos++
                Thread.sleep(3_000)
                if (encendida(ctx)) return "ENCENDIDA"
                Log.i(TAG, "encendido $encendidos: Android la ha vuelto a apagar (¿aún sin WiFi, o pregunta en la pantalla?)")
            }
            Thread.sleep(2_000)
        }
        return if (encendida(ctx)) "ENCENDIDA" else "sigue apagada (¿sin WiFi o sin «Permitir» en la pregunta de Android?)"
    }
}

/** Al arrancar el móvil (tras el primer desbloqueo). Solo atiende al aviso del sistema. */
open class ArranqueReceiver : BroadcastReceiver() {
    protected open val accion = Intent.ACTION_BOOT_COMPLETED

    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != accion) return
        Log.i("DepuracionWifi", "recibido ${intent.action}")
        DepuracionWifi.programar(ctx, 5_000)
    }
}

/** Lo mismo, a mano y solo desde el adb (permiso DUMP en el manifiesto): para probarlo sin reiniciar el móvil. */
class ArranquePruebaReceiver : ArranqueReceiver() {
    override val accion = "es.note10.mando.DEPURACION_WIFI"
}

class DepuracionWifiJob : JobService() {
    @Volatile private var parar = false

    override fun onStartJob(params: JobParameters): Boolean {
        parar = false
        Thread {
            val r = DepuracionWifi.asegurar(applicationContext) { parar }
            Log.i("DepuracionWifi", "depuración inalámbrica: $r")
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        parar = true
        return false
    }
}
