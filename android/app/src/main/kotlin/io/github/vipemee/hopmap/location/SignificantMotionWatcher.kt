package io.github.vipemee.hopmap.location

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.HandlerThread
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import io.github.vipemee.hopmap.util.LogFile

/**
 * TYPE_SIGNIFICANT_MOTION watcher: a one-shot hardware trigger that fires when the sensor hub
 * detects motion likely to change the location (starting to walk, bike, drive…). It is the
 * ultra-low-power WAKE-UP signal — no GPS, no wakelock, no continuous accelerometer sampling.
 *
 * The trigger fires once and must be re-armed: [start] re-arms it after every fire, so
 * [awaitTrigger] can be called repeatedly. It only signals "movement started" (edge from
 * still); while already moving (e.g. creeping in a traffic jam) it may NOT re-fire —
 * re-classification then comes from the regular fixes fed to the [MovementStateMachine].
 *
 * The listener must be registered on a thread WITH a Looper (HandlerThread here — the daemon
 * runs on Dispatchers.IO threads which have none).
 */
class SignificantMotionWatcher(context: Context) {

    companion object {
        private const val TAG = "SignificantMotion"
    }

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
    private val triggerChannel = Channel<Unit>(Channel.CONFLATED)

    private var thread: HandlerThread? = null
    private var listener: TriggerEventListener? = null

    @Synchronized
    fun start() {
        if (sensor == null) {
            LogFile.log(TAG, "TYPE_SIGNIFICANT_MOTION not available on this device")
            return
        }
        stop()
        thread = HandlerThread("significant-motion").apply { start() }
        val l = object : TriggerEventListener() {
            override fun onTrigger(event: TriggerEvent) {
                LogFile.log(TAG, "significant motion trigger fired")
                triggerChannel.trySend(Unit)
                // one-shot sensor: re-arm for the next movement start
                try {
                    sensorManager.requestTriggerSensor(this, sensor)
                } catch (e: Exception) {
                    LogFile.log(TAG, "re-arm failed: ${e.message}")
                }
            }
        }
        listener = l
        try {
            sensorManager.requestTriggerSensor(l, sensor)
        } catch (e: Exception) {
            LogFile.log(TAG, "requestTriggerSensor failed: ${e.message}")
        }
    }

    @Synchronized
    fun stop() {
        try {
            listener?.let { sensorManager.cancelTriggerSensor(it, sensor) }
        } catch (e: Exception) {
            LogFile.log(TAG, "cancelTriggerSensor failed: ${e.message}")
        }
        listener = null
        thread?.quitSafely()
        thread = null
    }

    /**
     * Suspends until the trigger fires or [timeoutMs] elapses.
     * Returns true when significant motion was detected before the timeout.
     */
    suspend fun awaitTrigger(timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) {
            triggerChannel.receive()
            true
        } ?: false
}
