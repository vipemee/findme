package io.github.vipemee.hopmap.auth

import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.vipemee.hopmap.util.LogFile
import java.net.URL

/**
 * Displays the Murena Login Flow v2 page in an isolated WebView.
 *
 * Why a WebView instead of the external browser: on murena.io (Nextcloud 33),
 * the authentication page stores a "stateToken" in the browser session, and the
 * authorization page (/login/v2/grant) checks it. If the browser has an old murena.io session,
 * multiple flow tabs, or preloads the URL, the stateToken no longer matches and
 * Murena returns "Access forbidden — state token does not match". A WebView with a fresh cookie
 * jar (app-specific, cleared on exit) avoids any session collision.
 *
 * Privacy: the Murena session stays confined to this WebView (app cookies only,
 * no third-party cookies, navigation restricted to HTTPS, cookies deleted on exit).
 *
 * Adapted from ShareMyLoc (LoginFlowActivity), ported to Kotlin.
 */
class LoginFlowActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SERVER = "server"
        const val EXTRA_LOGIN_URL = "login_url"
        const val EXTRA_POLL_ENDPOINT = "poll_endpoint"
        const val EXTRA_POLL_TOKEN = "poll_token"

        /** Sign-up mode: the WebView first loads the server's /signup/ page. */
        const val EXTRA_SIGNUP_MODE = "signup_mode"

        private const val TAG = "LoginFlowActivity"

        /**
         * A1-13: may the sign-in page navigate to [host]? Allowed: the server host itself, any
         * host of the server's domain (last two labels, e.g. *.murena.io for the SSO portal), and
         * the user's extra entries (exact host, or ".suffix").
         */
        fun isAllowedLoginHost(host: String?, serverHost: String, extra: List<String>): Boolean {
            if (host.isNullOrEmpty() || serverHost.isEmpty()) return false
            val h = host.lowercase()
            val s = serverHost.lowercase()
            if (h == s) return true
            val labels = s.split('.')
            val domain = if (labels.size >= 2) labels.takeLast(2).joinToString(".") else s
            if (h == domain || h.endsWith(".$domain")) return true
            return extra.any { e -> if (e.startsWith(".")) h.endsWith(e) || h == e.drop(1) else h == e }
        }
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

        setContentView(io.github.vipemee.hopmap.R.layout.activity_login_flow)
        // F7: system-bar insets. Whether or not the window is drawn edge to edge (Android 15+ on
        // a Fairphone 6 drew the header over the page), the header, the page and the status line
        // are pushed inside the status bar, the navigation bar, the cutout and the keyboard.
        val root = findViewById<android.view.View>(io.github.vipemee.hopmap.R.id.loginRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        val title = findViewById<TextView>(io.github.vipemee.hopmap.R.id.tvTitle)
        title.text = getString(
            if (signupMode) io.github.vipemee.hopmap.R.string.login_title_signup else io.github.vipemee.hopmap.R.string.login_title_signin,
            serverHost.ifEmpty { server },
        )

        // Cancel: top-left, stops the polling and returns to the Account screen. Nothing is stored
        // before the server confirms the approval, so a cancel never leaves a half-finished sign-in.
        findViewById<Button>(io.github.vipemee.hopmap.R.id.btnCancel).setOnClickListener { cancelSignIn() }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = cancelSignIn()
        })
        // The old "Open in browser" button was removed (F7-3): the external browser breaks this very
        // flow ("state token does not match", see the class comment) and it lets the sign-in page
        // leave the host allow-list below.
        if (signupMode) {
            findViewById<Button>(io.github.vipemee.hopmap.R.id.btnContinue).apply {
                visibility = android.view.View.VISIBLE
                setOnClickListener { startLoginFlowFromSignup() }
            }
        }

        // A1-13: always show which site the page comes from (the WebView has no URL bar).
        val tvHost = findViewById<TextView>(io.github.vipemee.hopmap.R.id.tvHost)
        tvHost.text = getString(io.github.vipemee.hopmap.R.string.login_page_host, serverHost)
        val extraHosts = SecureStore.loadLoginExtraHosts(this)

        val wv = findViewById<WebView>(io.github.vipemee.hopmap.R.id.webView)
        val s = wv.settings
        s.javaScriptEnabled = true // the Murena login page is a Vue app
        s.domStorageEnabled = true
        // Fit the page to the window width: text was cut at the right edge.
        s.useWideViewPort = false
        s.loadWithOverviewMode = false
        s.layoutAlgorithm = android.webkit.WebSettings.LayoutAlgorithm.TEXT_AUTOSIZING
        s.textZoom = 100
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(wv, false) // no third-party cookies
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
                if (url == "about:blank") return false
                if (https && isAllowedLoginHost(host, serverHost, extraHosts)) {
                    // Host only: sign-in URLs carry tokens (A1-10).
                    LogFile.log(TAG, "navigation allowed: $host")
                    return false
                }
                LogFile.log(TAG, "BLOCKED navigation: ${if (https) host else "non-https scheme"}")
                Toast.makeText(
                    this@LoginFlowActivity,
                    getString(io.github.vipemee.hopmap.R.string.login_blocked_host, host ?: url.substringBefore(':')),
                    Toast.LENGTH_LONG,
                ).show()
                return true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                // The Murena login container is wider than the window (about 6 percent), so text is
                // cut at the right edge: force every box to fit the width. Persistent style tag,
                // so elements the Vue app adds later are covered too.
                view.evaluateJavascript(
                    "(function(){if(document.getElementById('hm-fit'))return;var s=document.createElement('style');" +
                        "s.id='hm-fit';s.textContent='html,body{max-width:100vw;overflow-x:hidden}" +
                        "*{box-sizing:border-box;max-width:100%;min-width:0;overflow-wrap:anywhere}" +
                        "svg,img,.material-design-icon{flex-shrink:0;min-width:auto}" +
                        "button,button *{white-space:normal!important;text-overflow:clip!important;height:auto}';" +
                        "document.head.appendChild(s)})()",
                    null,
                )
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                val host = runCatching { URL(url).host }.getOrNull() ?: return
                tvHost.text = getString(io.github.vipemee.hopmap.R.string.login_page_host, host)
            }
        }
        webView = wv

        tvStatus = findViewById(io.github.vipemee.hopmap.R.id.tvStatus)
        tvStatus.setText(
            if (signupMode) io.github.vipemee.hopmap.R.string.login_status_signup else io.github.vipemee.hopmap.R.string.login_status_signin,
        )

        wv.loadUrl(if (signupMode) MurenaClient.signupUrl(serverUrl) else loginUrl)
        if (!signupMode) startPolling()
    }

    /** Cancel button and Back: stops the poll, discards the WebView session and returns to the caller. */
    private fun cancelSignIn() {
        cancelled = true
        setResult(RESULT_CANCELED)
        finish()
    }

    /** Sign-up mode: starts Login Flow v2 after account creation. */
    private fun startLoginFlowFromSignup() {
        tvStatus.text = "Preparing secure sign-in…"
        scope.launch {
            try {
                val init = MurenaClient.startLoginFlow(MurenaClient.normalizeServerUrl(serverUrl))
                pollEndpoint = init.pollEndpoint
                pollToken = init.pollToken
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Sign in to your Murena account, then approve access…"
                    webView?.loadUrl(init.loginUrl)
                    startPolling()
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "signup -> login flow error: ${LogFile.brief(e)}")
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Error: ${LogFile.brief(e)}"
                }
            }
        }
    }

    private fun startPolling() {
        val endpoint = pollEndpoint ?: return
        val token = pollToken ?: return
        scope.launch {
            var creds: MurenaClient.AppCredentials? = null
            // Poll interval / max attempts are user settings (AGENTS.md rule).
            val pollIntervalMs = SecureStore.loadLoginPollIntervalMs(this@LoginFlowActivity)
            val pollMaxAttempts = SecureStore.loadLoginPollMaxAttempts(this@LoginFlowActivity)
            for (i in 0 until pollMaxAttempts) {
                if (cancelled) break
                delay(pollIntervalMs)
                if (cancelled) break
                try {
                    creds = MurenaClient.pollLoginFlow(endpoint, token)
                    LogFile.log(TAG, "poll -> 200, credentials received")
                    break
                } catch (e: MurenaClient.LoginPendingException) {
                    // 404: not approved yet, keep polling.
                } catch (e: Exception) {
                    LogFile.log(TAG, "poll -> error: ${LogFile.brief(e)}")
                }
            }
            val result = creds
            if (result != null) {
                SecureStore.saveAccount(this@LoginFlowActivity, result)
                LogFile.log(TAG, "app password received") // no login name in the log (A1-10)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@LoginFlowActivity,
                        "Sign-in authorized for «${result.loginName}»",
                        Toast.LENGTH_LONG,
                    ).show()
                    setResult(RESULT_OK)
                    finish()
                }
            } else if (!cancelled) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@LoginFlowActivity,
                        "No approval received within 3 minutes. " +
                            "If Murena shows «Access forbidden — state token does not match», " +
                            "cancel and restart: the WebView starts from a fresh session.",
                        Toast.LENGTH_LONG,
                    ).show()
                    tvStatus.setText(io.github.vipemee.hopmap.R.string.login_status_failed)
                    setResult(RESULT_CANCELED)
                    finish()
                }
            }
        }
    }

    override fun onDestroy() {
        cancelled = true
        scope.cancel()
        // Privacy: no Murena session is left in the app's WebView.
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
