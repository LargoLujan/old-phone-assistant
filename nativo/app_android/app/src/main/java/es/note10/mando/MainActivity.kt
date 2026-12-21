package es.note10.mando

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.ui.unit.Density
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.Box
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.scaleOut
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * La app del mando (fase 2 de plan_nativo.md, desde el 7-12-2026): menú de consola con Cámara y Transcripción,
 * las apps del PC, la música y el volumen; Ajustes en la rueda de la barra. Habla con el portátil por el enlace (Enlace.kt) mientras está a la vista, con la pantalla encendida.
 */
class MainActivity : ComponentActivity() {
    companion object {
        /** La app está a la vista (entre onStart y onStop). */
        @Volatile var visible = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Perfiles.cargar(this)      // antes que los ajustes: dicen de qué perfil se leen
        Pref.version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: ""
        Transcripcion.cargar(this)
        Pref.cargar(this)
        Idioma.cargar(this)
        mirarPrueba(intent)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(background = Tema.fondo, surface = Tema.fondo, primary = Tema.acento)) {
                // todo un poco más pequeño (0.4.0): la pantalla del Note da para más frases y más botones a la vista
                val d = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(d.density * ESCALA, d.fontScale)) { App() }
            }
        }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); mirarPrueba(intent) }

    /** Con la Presentación a la vista, los botones de volumen pasan las diapositivas (subir, la siguiente). */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val k = event.keyCode
        if (Presentacion.activa.value && (k == android.view.KeyEvent.KEYCODE_VOLUME_UP || k == android.view.KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                Presentacion.pulsar(if (k == android.view.KeyEvent.KEYCODE_VOLUME_UP) "siguiente" else "anterior")
                window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    /** Prueba de turnos por adb (solo la app de depuración): am start ... --ez prueba_turnos true */
    private fun mirarPrueba(i: Intent?) {
        if (i == null || !TranscripcionService.depurable(this)) return
        // --ez prueba_grabar true|false: grabar y guardar solo (o nada de eso), solo en memoria y solo para esa prueba:
        // al acabar vuelven los ajustes guardados del usuario. (Hasta el 8-12, «false» recargaba sus ajustes, y si él
        // tenía «Guardar la conversación» encendido, la prueba grababa igual.)
        if (i.hasExtra("prueba_grabar")) i.getBooleanExtra("prueba_grabar", false).let {
            Transcripcion.grabarYo.value = it; Transcripcion.grabarTodo.value = it; Transcripcion.guardarSolo.value = it
            Transcripcion.ajustesDePrueba = true
        }
        // --ez prueba_guardar_solo false: graba pero no guarda sola (para probar «Enviar al PC» con su audio)
        if (i.hasExtra("prueba_guardar_solo")) { Transcripcion.guardarSolo.value = i.getBooleanExtra("prueba_guardar_solo", false); Transcripcion.ajustesDePrueba = true }
        if (i.getBooleanExtra("prueba_turnos", false)) Transcripcion.pruebaPendiente.value = true
        // --es prueba_foto <fichero en files/> [--es prueba_foto_perfil <id>]: importa esa imagen como foto del perfil
        // (para probar el recorte sin abrir la galería). La imagen de prueba la pone y la borra quien prueba.
        i.getStringExtra("prueba_foto")?.let { nombre ->
            val id = i.getStringExtra("prueba_foto_perfil") ?: Perfiles.activoId.value
            val f = java.io.File(filesDir, nombre)
            Thread {
                val ok = Perfiles.importarFoto(this, id) { if (f.isFile) f.inputStream() else null }
                android.util.Log.i("Mando", "prueba_foto: " + (if (ok) "importada" else "no sirve"))
                if (ok) runOnUiThread { Perfiles.de(id)?.let { Perfiles.cambiar(this, it.copy(icono = "foto", fotoVer = System.currentTimeMillis())) } }
            }.start()
        }
    }

    // WebcamApp: el servicio de la webcam se arranca con la app a la vista (si no, Android 12 no le deja la cámara en
    // segundo plano) y no se para en onStop
    override fun onStart() { super.onStart(); visible = true; Enlace.empezar(this); Giro.app(this, true); VistaPrevia.vigilar(this); WebcamApp.empezar(this) }
    // con una transcripción en marcha el enlace sigue (pantalla apagada en clase): se cierra cuando ella acaba
    override fun onStop() { visible = false; VistaPrevia.dejarDeVigilar(); Giro.app(this, false); if (!TranscripcionService.activa) Enlace.parar(); super.onStop() }
}

/** Escala de toda la interfaz (1 = la de Android). */
private const val ESCALA = 0.86f

@Composable
private fun App() {
    // arranque en frío: intro → carga → menú; si no toca (Arranque.saltar), directo al menú
    var arranque by remember { mutableIntStateOf(if (Arranque.saltar()) 2 else if (Pref.animacionesReducidas.value) 1 else 0) }
    var abierta by rememberSaveable { mutableStateOf<String?>(null) }
    var origen by remember { mutableStateOf(TransformOrigin.Center) }
    val volver = { abierta = null }
    BackHandler(enabled = abierta != null) { abierta = null }
    val ctx = LocalContext.current
    val estado by Enlace.estado
    val prueba by Transcripcion.pruebaPendiente
    LaunchedEffect(estado, prueba) {
        if (prueba) arranque = 2
        if (prueba && estado == Enlace.Estado.CONECTADO) {
            Transcripcion.pruebaPendiente.value = false
            abierta = Seccion.TRANSCRIPCION.name
            TranscripcionService.empezar(ctx, "prueba")?.let { Enlace.aviso.value = System.currentTimeMillis() to it }
        }
    }
    AnimatedContent(
        targetState = arranque,
        transitionSpec = {
            if (targetState == 2) (fadeIn(tween(420)) togetherWith (fadeOut(tween(380)) + scaleOut(tween(420), targetScale = 1.08f)))
            else (fadeIn(tween(350)) togetherWith fadeOut(tween(300)))
        },
        label = "arranque",
    ) { fase ->
        when (fase) {
            0 -> Intro { arranque = 1 }
            1 -> PantallaCarga { Arranque.hecho = true; arranque = 2 }
            else -> {
                LaunchedEffect(Unit) { Arranque.hecho = true }
                AnimatedContent(
                    targetState = abierta,
                    transitionSpec = {
                        val o = origen
                        if (targetState != null && initialState == null)       // abrir: crece desde su tarjeta
                            (scaleIn(tween(420, easing = FastOutSlowInEasing), initialScale = 0.22f, transformOrigin = o) + fadeIn(tween(240))) togetherWith
                                (fadeOut(tween(300)) + scaleOut(tween(420), targetScale = 1.1f))
                        else if (targetState == null)                            // volver: encoge hacia su tarjeta
                            ((fadeIn(tween(300)) + scaleIn(tween(420), initialScale = 1.1f)) togetherWith
                                (scaleOut(tween(380, easing = FastOutSlowInEasing), targetScale = 0.22f, transformOrigin = o) + fadeOut(tween(300, delayMillis = 80))))
                                .apply { targetContentZIndex = -1f }
                        else (fadeIn(tween(220)) togetherWith fadeOut(tween(160)))
                    },
                    label = "pantalla",
                ) { nombre ->
                    when (val sec = Seccion.de(nombre)) {
                        null -> Inicio { s, o -> origen = o; abierta = s.name }
                        else -> Box(Modifier.fillMaxSize()) {
                            FondoMalla(animado = false)            // quieto: las secciones no gastan en animar el fondo
                            when (sec) {
                                Seccion.CAMARA -> PantallaCamara(volver)
                                Seccion.TRANSCRIPCION -> PantallaTranscripcion(volver)
                                Seccion.AJUSTES -> PantallaAjustes(volver)
                                Seccion.MONITOR -> PantallaMonitor(volver)
                                Seccion.PERFILES -> PantallaPerfiles(volver)
                                Seccion.PRESENTACION -> PantallaPresentacion(volver)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EnConstruccion(s: Seccion, alVolver: () -> Unit) {
    Column(Modifier.fillMaxSize().background(Tema.fondo)) {
        CabeceraSeccion(s, alVolver)
        Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            DibujoIcono(s.icono, Tema.gris, Modifier.size(72.dp))
            Spacer(Modifier.height(16.dp))
            Text("En construcción", color = Tema.texto, fontSize = 20.sp)
            Text("Esta sección llega en el siguiente paso.", color = Tema.suave, fontSize = 15.sp, textAlign = TextAlign.Center)
        }
    }
}
