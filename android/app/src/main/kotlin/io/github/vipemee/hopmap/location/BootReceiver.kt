package io.github.vipemee.hopmap.location

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.sync.SyncScheduler
import io.github.vipemee.hopmap.util.LogFile

/**
 * On device boot: reschedules the periodic WorkManager sync.
 *
 * The sharing foreground service is NOT restarted here: since Android 12, a foreground service
 * cannot be started from the background (BOOT_COMPLETED is not an
 * exemption). It is restarted by HomeActivity the next time the app is opened if
 * sharing was active (SecureStore.loadSharingActive).
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        LogFile.init(context)
        // onReceive runs on the MAIN thread: stay disk-free (StrictMode violations / ANR).
        // goAsync keeps the process alive until the reschedule (SecureStore reads) is done.
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            try {
                SyncScheduler.enqueue(context)
                LogFile.log(TAG, "BOOT_COMPLETED: sync alarm rescheduled")
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
