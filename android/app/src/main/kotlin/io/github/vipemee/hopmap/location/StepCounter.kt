package io.github.vipemee.hopmap.location

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import io.github.vipemee.hopmap.auth.SecureStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Hardware step counter (TYPE_STEP_COUNTER, NON-wakeup): the sensor hub counts steps even
 * while the CPU sleeps, and reading it costs nothing extra when the app is already awake
 * (each location cycle). The wakeup variant is deliberately NOT used — it would wake the
 * AP per batch for no benefit (significant motion already covers "wake on movement").
 *
 * Used two ways:
 * - the step delta since the last cycle is stored on each trace point ("steps" property);
 * - in [MovementStateMachine], steps > 0 is WALKING evidence when no fresh GPS speed exists
 *   (indoors / coarse network fixes), before falling back to the accelerometer. In a car
 *   the counter stays at 0, so it also corroborates VEHICLE when speed is missing.
 */
object StepCounter {

    /**
     * One-shot read of the cumulative step counter; returns the delta since the last call
     * (null on first read, when the sensor is absent, or after a counter reset/reboot),
     * and stores the new baseline.
     */
    fun sampleDelta(context: Context, waitMs: Long = 2_000L): Long? {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensor = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER, false) ?: return null
        val latch = CountDownLatch(1)
        val box = longArrayOf(-1L)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.sensor.type == Sensor.TYPE_STEP_COUNTER) {
                    box[0] = event.values[0].toLong()
                    latch.countDown()
                }
            }
            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
        }
        // One-shot read needs a Looper thread (callers are on Dispatchers.IO, which has none).
        val thread = android.os.HandlerThread("step-sample").apply { start() }
        try {
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, android.os.Handler(thread.looper))
            latch.await(waitMs, TimeUnit.MILLISECONDS)
        } finally {
            sm.unregisterListener(listener)
            thread.quitSafely()
        }
        val current = box[0]
        if (current < 0) return null
        val last = SecureStore.loadLastStepCount(context)
        SecureStore.saveLastStepCount(context, current)
        // Counter resets on reboot: current < last → no reliable delta.
        return if (last >= 0 && current >= last) current - last else null
    }
}
