package es.note10.mando

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager

/**
 * Servicio en primer plano que corre la medición: así sigue con la pantalla apagada, como irá la transcripción
 * de verdad. Mantiene la CPU despierta (wake lock parcial) solo mientras mide, como mucho 2 horas.
 */
class MedicionService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("medicion", "Medición", NotificationManager.IMPORTANCE_LOW))
        val aviso = Notification.Builder(this, "medicion")
            .setContentTitle("Midiendo los modelos de voz")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        startForeground(1, aviso)
        // una medición a la vez, y nunca con la transcripción en marcha (mismo socket y otro ~1 GB de modelos)
        if (Medicion.corriendo) return START_NOT_STICKY
        if (TranscripcionService.activa) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY }
        Medicion.corriendo = true
        val despierto = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "note10mando:medicion")
            .apply { acquire(2 * 60 * 60 * 1000L) }
        val extras = intent?.extras ?: Bundle()
        Thread({
            try {
                Medicion(this, extras).correr()
            } finally {
                if (despierto.isHeld) despierto.release()
                Medicion.corriendo = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, "medicion").start()
        return START_NOT_STICKY
    }
}
