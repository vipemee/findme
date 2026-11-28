package org.findme.app.location

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Détection de mouvement par accéléromètre (ADR 10) : filtre passe-bas sur la norme du vecteur,
 * l'écart au-delà d'un seuil = mouvement ; sinon, « à l'arrêt » après STILL_AFTER_MS.
 * Aucun wakelock : le capteur est échantillonné par le système.
 */
class MovementDetector(
    context: Context,
    private val onChange: (moving: Boolean) -> Unit = {},
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var gravity = 0.0
    private var initialized = false
    private var stillSince = 0L

    @Volatile
    var moving: Boolean = false
        private set

    fun start() {
        if (accelerometer == null) {
            moving = true // pas de capteur : on suppose l'appareil en mouvement
            return
        }
        sensorManager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_NORMAL)
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val x = event.values[0].toDouble()
        val y = event.values[1].toDouble()
        val z = event.values[2].toDouble()
        val mag = sqrt(x * x + y * y + z * z)
        if (!initialized) {
            gravity = mag
            initialized = true
            return
        }
        gravity = 0.9 * gravity + 0.1 * mag // passe-bas
        val delta = abs(mag - gravity)
        val now = System.currentTimeMillis()
        if (delta > STILL_THRESHOLD_MPS2) {
            stillSince = 0L
            if (!moving) {
                moving = true
                onChange(true)
            }
        } else {
            if (stillSince == 0L) stillSince = now
            if (moving && now - stillSince > STILL_AFTER_MS) {
                moving = false
                onChange(false)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}

    companion object {
        private const val STILL_THRESHOLD_MPS2 = 0.4 // m/s² au-delà du bruit du capteur
        private const val STILL_AFTER_MS = 90_000L   // 1 min 30 sans mouvement = « à l'arrêt »
    }
}
