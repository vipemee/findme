package io.github.vipemee.hopmap.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.util.LogFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * F10-3: last-gasp and recovery events. Registered while the recording service runs (these broadcasts are
 * not delivered to manifest receivers on current Android): low battery, battery OK again, shutdown, and a
 * change of the location switch. Each one writes a status at once (best effort: a shutdown gives a second
 * or two). Location off and a revoked permission are also visible as the reason codes `location_off` and
 * `permission_missing` of every later status, so the sentence survives the silence.
 */
class GaspReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val gasp = when (intent.action) {
            Intent.ACTION_BATTERY_LOW -> "battery_low"
            Intent.ACTION_SHUTDOWN -> "shutdown"
            else -> null
        }
        val clear = intent.action == Intent.ACTION_BATTERY_OKAY
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (gasp != null) SecureStore.saveGasp(app, gasp)
                if (clear) SecureStore.saveGasp(app, null)
                if (gasp != null) SecureStore.logEvent(app, "last_gasp", gasp)
                LogFile.log("GaspReceiver", "broadcast ${intent.action?.substringAfterLast('.')} handled")
                StatusPublisher.publishNow(app)
            } catch (e: Exception) {
                LogFile.log("GaspReceiver", "status not sent: ${LogFile.brief(e)}")
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        fun filter() = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_BATTERY_OKAY)
            addAction(Intent.ACTION_SHUTDOWN)
            addAction(android.location.LocationManager.MODE_CHANGED_ACTION)
        }
    }
}
