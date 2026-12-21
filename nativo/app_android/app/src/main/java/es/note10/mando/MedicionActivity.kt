package es.note10.mando

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Pantalla de la medición: solo la lanza (en un servicio en primer plano, para que siga con la pantalla apagada)
 * y enseña cómo va. Toda la medición está en Medicion.kt. Ejemplos de lanzamiento, ahí.
 */
class MedicionActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.fillMaxSize().padding(24.dp)) { Text(Medicion.estado.value, fontSize = 18.sp) }
            }
        }
        if (savedInstanceState == null) lanzar(intent)
    }

    // si la pantalla ya estaba abierta, Android le entrega aquí la orden nueva en vez de crear otra
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        lanzar(intent)
    }

    private fun lanzar(i: Intent) {
        if (!Medicion.corriendo && i.hasExtra("prueba")) {
            startForegroundService(Intent(this, MedicionService::class.java).putExtras(i))
        }
    }

    override fun onResume() { super.onResume(); Medicion.reanudada = true }
    override fun onPause() { Medicion.reanudada = false; super.onPause() }
}
