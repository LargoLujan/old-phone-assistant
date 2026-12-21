package es.note10.mando

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log

/**
 * Qué cámara de Android es cada lente de la app (1.0.7, 21-12-2026), para cualquier móvil y no solo el Note 10+, que
 * tenía los números fijos (principal 0, delantera 1, gran angular 2):
 * - «back»: la primera trasera que Android deja abrir a las apps (en casi todos los móviles, la 0);
 * - «front»: la primera delantera;
 * - «wide»: otra trasera con la focal claramente más corta que la principal; si no hay, ninguna.
 * Se calcula una vez: las cámaras de un móvil no cambian.
 */
object Camaras {
    private const val TAG = "Camaras"
    @Volatile private var mapa: Map<String, String?>? = null

    fun id(man: CameraManager?, lente: String): String? {
        val m = mapa ?: man?.let { calcular(it) }?.also { mapa = it } ?: return null
        return m[if (lente == "front" || lente == "wide") lente else "back"]
    }

    private fun calcular(man: CameraManager): Map<String, String?>? {
        val ids = runCatching { man.cameraIdList.toList() }.getOrNull() ?: return null
        fun car(id: String) = runCatching { man.getCameraCharacteristics(id) }.getOrNull()
        fun hacia(id: String) = car(id)?.get(CameraCharacteristics.LENS_FACING)
        fun focal(id: String) = car(id)?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull()
        val traseras = ids.filter { hacia(it) == CameraCharacteristics.LENS_FACING_BACK }
        val principal = traseras.firstOrNull() ?: ids.firstOrNull { hacia(it) == CameraCharacteristics.LENS_FACING_EXTERNAL }
        val fp = principal?.let { focal(it) }
        val gran = if (fp == null) null else traseras.filter { it != principal }
            .mapNotNull { id -> focal(id)?.takeIf { it < fp * 0.85f }?.let { id to it } }
            .minByOrNull { it.second }?.first
        val m = mapOf("back" to principal, "front" to ids.firstOrNull { hacia(it) == CameraCharacteristics.LENS_FACING_FRONT }, "wide" to gran)
        Log.i(TAG, "cámaras $ids → principal ${m["back"]}, delantera ${m["front"]}, gran angular ${m["wide"]}")
        return m
    }
}
