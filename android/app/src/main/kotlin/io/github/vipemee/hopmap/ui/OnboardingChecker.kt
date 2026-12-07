package io.github.vipemee.hopmap.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.CheckBox
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import io.github.vipemee.hopmap.R
import io.github.vipemee.hopmap.auth.SecureStore

/**
 * Startup check of the settings required for the app's "daemon" operation:
 * - location permission (fine) + background (API 29+) + notifications (API 33+);
 * - battery optimization "unrestricted" (so the 15-min alarm and the foreground service
 *   survive Doze);
 * - at least one location provider enabled (GPS or network).
 *
 * If something is missing, a dialog explains what to do, offers to open the
 * relevant system settings, and a "don't show again" checkbox (persisted) allows
 * disabling these reminders.
 */
object OnboardingChecker {

    private const val KEY_DISMISSED = "onboarding_dismissed"

    fun maybePrompt(activity: AppCompatActivity) {
        if (SecureStore.loadOnboardingDismissed(activity)) return
        val missing = missingSettings(activity)
        if (missing.isEmpty()) return

        val cb = CheckBox(activity).apply {
            text = activity.getString(R.string.onboarding_dont_show_again)
            setPadding(0, 24, 0, 0)
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.onboarding_title)
            .setMessage(missing.joinToString("\n") { "• $it" })
            .setView(cb)
            .setPositiveButton(R.string.onboarding_open_settings) { _, _ ->
                if (cb.isChecked) SecureStore.saveOnboardingDismissed(activity, true)
                openRelevantSettings(activity)
            }
            .setNegativeButton(R.string.onboarding_later) { _, _ ->
                if (cb.isChecked) SecureStore.saveOnboardingDismissed(activity, true)
            }
            .setCancelable(true)
            .show()
    }

    /** List of missing settings (displayable strings). */
    private fun missingSettings(context: Context): List<String> {
        val out = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            out.add(context.getString(R.string.onboarding_need_fine_location))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            out.add(context.getString(R.string.onboarding_need_background_location))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            out.add(context.getString(R.string.onboarding_need_notifications))
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(context.packageName)) {
            out.add(context.getString(R.string.onboarding_need_battery))
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val locationOn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
        if (!locationOn) {
            out.add(context.getString(R.string.onboarding_need_gps))
        }
        return out
    }

    /** Opens the most relevant settings: location if off, else battery if restricted, else app details. */
    private fun openRelevantSettings(activity: AppCompatActivity) {
        val lm = activity.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val locationOn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
        if (!locationOn) {
            try {
                activity.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                return
            } catch (_: Exception) {
                // fallback below
            }
        }
        val pm = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(activity.packageName)) {
            try {
                val i = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${activity.packageName}"),
                )
                activity.startActivity(i)
                return
            } catch (e: Exception) {
                // fallback below
            }
        }
        try {
            activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${activity.packageName}")
            })
        } catch (e: Exception) {
            try {
                activity.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }
}
