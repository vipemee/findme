package org.findme.app.auth

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.findme.app.util.LogFile
import java.net.URL

/**
 * Affiche la page de Login Flow v2 de Murena dans une WebView isolée.
 *
 * Pourquoi une WebView plutôt que le navigateur externe : sur murena.io (Nextcloud 33),
 * la page d'authentification dépose un « stateToken » dans la session du navigateur, et la
 * page d'autorisation (/login/v2/grant) le vérifie. Si le navigateur a une session murena.io
 * ancienne, plusieurs onglets de flow, ou précharge l'URL, le stateToken ne correspond plus et
 * Murena renvoie « Access forbidden — state token does not match ». Une WebView avec un jar de
 * cookies neuf (propre à l'app, vidé à la sortie) évite toute collision de session.
 *
 * Confidentialité : la session Murena reste confinée à cette WebView (cookies de l'app uniquement,
 * aucun cookie tiers, navigation restreinte au HTTPS, cookies supprimés en sortie).
 *
 * Repris de ShareMyLoc (LoginFlowActivity), porté en Kotlin.
 */
class LoginFlowActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SERVER = "server"
        const val EXTRA_LOGIN_URL = "login_url"
        const val EXTRA_POLL_ENDPOINT = "poll_endpoint"
        const val EXTRA_POLL_TOKEN = "poll_token"

        /** Mode création de compte : la WebView charge d'abord la page /signup/ du serveur. */
        const val EXTRA_SIGNUP_MODE = "signup_mode"

        private const val TAG = "LoginFlowActivity"
        private const val POLL_INTERVAL_MS = 5000L
        private const val POLL_MAX_ATTEMPTS = 36 // ~3 minutes
    }

    private var serverHost: String = ""
    private var serverUrl: String = ""
    private var signupMode: Boolean = false
    private var pollEndpoint: String? = null
    private var pollToken: String? = null
    private var webView: WebView? = null
    private lateinit var tvStatus: TextView
    @Volatile
    private var cancelled = false
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogFile.init(this)

        val server = intent.getStringExtra(EXTRA_SERVER) ?: ""
        serverUrl = server
        serverHost = try {
            URL(server).host
        } catch (e: Exception) {
            ""
        }
        val loginUrl = intent.getStringExtra(EXTRA_LOGIN_URL) ?: ""
        pollEndpoint = intent.getStringExtra(EXTRA_POLL_ENDPOINT)
        pollToken = intent.getStringExtra(EXTRA_POLL_TOKEN)
        signupMode = intent.getBooleanExtra(EXTRA_SIGNUP_MODE, false)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val pad = (16 * resources.displayMetrics.density).toInt()
        root.setPadding(pad, pad, pad, pad)

        val title = TextView(this).apply {
            text = if (signupMode) {
                "Créez votre compte sur $server, puis revenez ici"
            } else {
                "Validez la connexion sur $server"
            }
            textSize = 16f
            setPadding(0, 0, 0, pad / 2)
        }
        root.addView(title)

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnCancel = Button(this).apply {
            text = "Annuler"
            setOnClickListener {
                cancelled = true
                setResult(RESULT_CANCELED)
                finish()
            }
        }
        buttons.addView(btnCancel)
        if (signupMode) {
            val btnContinue = Button(this).apply {
                text = "Compte créé → connexion"
                setOnClickListener { startLoginFlowFromSignup() }
            }
            buttons.addView(btnContinue)
        }
        if (!signupMode) {
            val btnExternal = Button(this).apply {
                text = "Ouvrir dans le navigateur"
                setOnClickListener {
                    try {
                        val i = Intent(Intent.ACTION_VIEW, Uri.parse(loginUrl))
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(i)
                        tvStatus.text = "Si le navigateur affiche « state token does not match », revenez ici et utilisez la WebView (session neuve)."
                    } catch (e: ActivityNotFoundException) {
                        Toast.makeText(this@LoginFlowActivity, "Aucun navigateur disponible", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            buttons.addView(btnExternal)
        }
        root.addView(buttons)

        val wv = WebView(this)
        val s = wv.settings
        s.javaScriptEnabled = true // la page de login Murena est une app Vue
        s.domStorageEnabled = true
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(wv, false) // aucun cookie tiers
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                val u = try {
                    URL(url)
                } catch (e: Exception) {
                    null
                }
                val https = u != null && "https".equals(u.protocol, ignoreCase = true)
                val host = u?.host
                if (https) {
                    // Toute navigation HTTPS est autorisée (le flux Murena peut passer par
                    // d'autres hôtes du groupe, ex. portail de compte) ; on journalise tout.
                    val interne = host != null && host.equals(serverHost, ignoreCase = true)
                    LogFile.log(TAG, "navigation " + (if (interne) "interne" else "externe https") + ": " + url)
                    return false // on laisse la WebView charger
                }
                if (url == "about:blank") {
                    return false
                }
                LogFile.log(TAG, "navigation BLOQUÉE (schéma non https): $url")
                Toast.makeText(this@LoginFlowActivity, "Navigation non HTTPS bloquée", Toast.LENGTH_SHORT).show()
                return true
            }
        }
        webView = wv
        root.addView(wv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        tvStatus = TextView(this).apply {
            text = if (signupMode) {
                "Créez votre compte (offre Murena Workspace), puis cliquez sur « Compte créé → connexion »."
            } else {
                "Connectez-vous à votre compte Murena, puis approuvez l'accès…"
            }
            setPadding(0, pad / 2, 0, 0)
        }
        root.addView(tvStatus)

        setContentView(root)

        wv.loadUrl(if (signupMode) MurenaClient.signupUrl(serverUrl) else loginUrl)
        if (!signupMode) startPolling()
    }

    /** Mode création de compte : lance le Login Flow v2 après la création du compte. */
    private fun startLoginFlowFromSignup() {
        tvStatus.text = "Préparation de la connexion sécurisée…"
        scope.launch {
            try {
                val init = MurenaClient.startLoginFlow(MurenaClient.normalizeServerUrl(serverUrl))
                pollEndpoint = init.pollEndpoint
                pollToken = init.pollToken
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Connectez-vous à votre compte Murena, puis approuvez l'accès…"
                    webView?.loadUrl(init.loginUrl)
                    startPolling()
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "signup -> login flow erreur: ${e.message}")
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Erreur : ${e.message}"
                }
            }
        }
    }

    private fun startPolling() {
        val endpoint = pollEndpoint ?: return
        val token = pollToken ?: return
        scope.launch {
            var creds: MurenaClient.AppCredentials? = null
            for (i in 0 until POLL_MAX_ATTEMPTS) {
                if (cancelled) break
                delay(POLL_INTERVAL_MS)
                if (cancelled) break
                try {
                    creds = MurenaClient.pollLoginFlow(endpoint, token)
                    LogFile.log(TAG, "poll -> 200, identifiants reçus")
                    break
                } catch (e: MurenaClient.LoginPendingException) {
                    // 404 : pas encore validé, on continue.
                } catch (e: Exception) {
                    LogFile.log(TAG, "poll -> erreur: ${e.message}")
                }
            }
            val result = creds
            if (result != null) {
                SecureStore.saveAccount(this@LoginFlowActivity, result)
                LogFile.log(TAG, "mot de passe d'application reçu pour ${result.loginName}")
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@LoginFlowActivity,
                        "Connexion autorisée pour « ${result.loginName} »",
                        Toast.LENGTH_LONG,
                    ).show()
                    setResult(RESULT_OK)
                    finish()
                }
            } else if (!cancelled) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@LoginFlowActivity,
                        "Aucune validation reçue après 3 minutes. " +
                            "Si Murena affiche « Access forbidden — state token does not match », " +
                            "annulez et relancez : la WebView repart d'une session neuve.",
                        Toast.LENGTH_LONG,
                    ).show()
                    tvStatus.text = "Échec ou abandon de la validation. Annulez et relancez la connexion."
                    setResult(RESULT_CANCELED)
                    finish()
                }
            }
        }
    }

    override fun onDestroy() {
        cancelled = true
        scope.cancel()
        // Confidentialité : on ne laisse aucune session Murena dans la WebView de l'app.
        webView?.apply {
            stopLoading()
            loadUrl("about:blank")
            clearHistory()
            clearCache(true)
            destroy()
        }
        webView = null
        val cm = CookieManager.getInstance()
        cm.removeAllCookies(null)
        cm.flush()
        super.onDestroy()
    }
}
