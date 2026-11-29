package org.findme.app.ui

import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.findme.app.R
import org.findme.app.auth.SecureStore
import org.findme.app.sync.SoloSync
import org.findme.app.util.LogFile
import org.findme.app.webdav.DavCredentials
import org.findme.app.webdav.WebDavClient

/**
 * Invites **once only** (as long as nothing is remembered) to enter the Murena password
 * to enable the sealed trace of the local webapp (ADR 16): the password is never
 * transmitted — it is only used to locally derive the `keystore.sealed` key, remembered
 * encrypted at rest if the user accepts. Auto re-sealing is then handled by
 * [SoloSync.publishPosition]. Called on sign-in (LoginFlowActivity) and on app open
 * with a saved account (HomeActivity).
 */
object SealedKeyPrompt {

    private const val TAG = "SealedKeyPrompt"

    fun maybePrompt(activity: AppCompatActivity, scope: CoroutineScope) {
        if (SecureStore.loadAccount(activity) == null) return
        if (SecureStore.loadSealedKeyPassphrase(activity) != null) return

        val et = android.widget.EditText(activity).apply {
            hint = activity.getString(R.string.sealed_key_passphrase)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val cbRemember = android.widget.CheckBox(activity).apply {
            text = activity.getString(R.string.sealed_key_remember)
            isChecked = true
        }
        val layout = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
            addView(android.widget.TextView(activity).apply {
                text = activity.getString(R.string.sealed_key_note)
                textSize = 12f
            })
            addView(et)
            addView(cbRemember)
        }

        AlertDialog.Builder(activity)
            .setTitle(R.string.sealed_key_prompt_title)
            .setView(layout)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val pass = et.text.toString()
                if (pass.length < 8) {
                    Toast.makeText(activity, R.string.sealed_key_too_short, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                SecureStore.saveSealedKeyPassphrase(activity, if (cbRemember.isChecked) pass else null)
                // Seal the current trace in the background (doesn't block sign-in).
                scope.launch(Dispatchers.IO) {
                    try {
                        val account = SecureStore.loadAccount(activity) ?: return@launch
                        val dav = WebDavClient()
                        val base = dav.findAccountBase(account.server, DavCredentials.Account(account.loginName, account.appPassword))
                        val solo = SoloSync.prepare(activity, dav, account, base, SecureStore.getOrCreateMemberId(activity))
                        solo.publishSealedTrace(activity, pass)
                        LogFile.log(TAG, "sealed trace published automatically after sign-in")
                    } catch (e: Exception) {
                        LogFile.log(TAG, "auto-seal after sign-in: ${e.message}")
                    }
                }
                Toast.makeText(activity, R.string.sealed_key_done, Toast.LENGTH_LONG).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
