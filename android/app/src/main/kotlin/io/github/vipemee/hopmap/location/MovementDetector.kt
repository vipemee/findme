package io.github.vipemee.hopmap.location

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Motion detection via accelerometer (ADR 10): low-pass filter on the vector norm,
 * deviation beyond a threshold (user setting) = motion; otherwise "stopped" after a
 * configurable stillness delay (user setting). No wakelock: the sensor is sampled by the system.
 */
class MovementDetector(
    context: Context,
    private val onChange: (moving: Boolean) -> Unit = {},
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    // Thresholds are user settings (AGENTS.md rule: never hardcoded constants).
    private val stillThresholdMps2 = io.github.vipemee.hopmap.auth.SecureStore.loadStillThresholdMps2(context)
    private val stillAfterMs = io.github.vipemee.hopmap.auth.SecureStore.loadStillAfterMs(context)

    private var gravity = 0.0
    private var initialized = false
    private var stillSince = 0L

    @Volatile
    var moving: Boolean = false
        private set

    fun start(handler: android.os.Handler? = null) {
        if (accelerometer == null) {
            moving = true // no sensor: assume the device is moving
            return
        }
        if (handler != null) {
            sensorManager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_NORMAL, handler)
        } else {
            // Caller thread must have a Looper (main thread in the foreground service).
            sensorManager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_NORMAL)
        }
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
        gravity = 0.9 * gravity + 0.1 * mag // low-pass
        val delta = abs(mag - gravity)
        val now = System.currentTimeMillis()
        if (delta > stillThresholdMps2) {
            stillSince = 0L
            if (!moving) {
                moving = true
                onChange(true)
            }
        } else {
            if (stillSince == 0L) stillSince = now
            if (moving && now - stillSince > stillAfterMs) {
                moving = false
                onChange(false)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}

    companion object {
        /**
         * One-shot motion sample for the daemon (app closed): registers the accelerometer,
         * waits up to [waitMs] for a motion event. Returns true when motion was detected,
         * false when the device stayed still, and true when there is no accelerometer
         * (assume moving — the safe choice for the recording interval).
         */
        suspend fun sampleMotion(context: Context, waitMs: Long = 2_000L): Boolean {
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            if (sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) == null) return true
            val latch = java.util.concurrent.CountDownLatch(1)
            val detector = MovementDetector(context) { moving -> if (moving) latch.countDown() }
            // The daemon calls this from a Dispatchers.IO thread, which has NO Looper:
            // registerListener without a Handler would throw there — use a HandlerThread.
            val thread = android.os.HandlerThread("motion-sample").apply { start() }
            val handler = android.os.Handler(thread.looper)
            try {
                detector.start(handler)
                latch.await(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                return detector.moving
            } finally {
                detector.stop()
                thread.quitSafely()
            }
        }
    }
}
