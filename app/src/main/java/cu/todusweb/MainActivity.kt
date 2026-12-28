package cu.todusweb

import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    private lateinit var prefs: SharedPreferences
    private lateinit var logView: TextView
    private lateinit var logPanel: LinearLayout
    private lateinit var urlInput: EditText
    private lateinit var webView: WebView
    private var logVisible = false

    private val logListener: (String) -> Unit = { msg ->
        runOnUiThread { logView.append("$msg\n") }
    }

    companion object {
        const val PREFS = "todus_web"
        const val KEY_PHONE = "phone"
        const val KEY_SERVER = "server"
        const val DEFAULT_SERVER = "5353783684"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)

        val setupRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }

        setupRoot.addView(TextView(this).apply {
            text = "ToDus Web"
            textSize = 22f
            setPadding(0, 0, 0, 16)
        })

        setupRoot.addView(TextView(this).apply { text = "Tu número ToDus:" })
        val phoneInput = EditText(this).apply {
            hint = "ej: 5353014198"
            setText(prefs.getString(KEY_PHONE, ""))
        }
        setupRoot.addView(phoneInput)

        setupRoot.addView(TextView(this).apply { text = "Servidor ToDus:" })
        val serverInput = EditText(this).apply {
            setText(prefs.getString(KEY_SERVER, DEFAULT_SERVER))
        }
        setupRoot.addView(serverInput)

        val connectBtn = Button(this).apply {
            text = "Conectar y navegar"
            setOnClickListener {
                val phone = phoneInput.text.toString().trim()
                val server = serverInput.text.toString().trim()
                if (phone.isEmpty() || server.isEmpty()) return@setOnClickListener
                prefs.edit().putString(KEY_PHONE, phone).putString(KEY_SERVER, server).apply()
                startTodusService(phone, server)
                openBrowser()
            }
        }
        setupRoot.addView(connectBtn)

        val disconnectBtn = Button(this).apply {
            text = "Desconectar"
            setOnClickListener {
                val i = Intent(this@MainActivity, TodusService::class.java).apply {
                    action = TodusService.ACTION_STOP
                }
                startService(i)
            }
        }
        setupRoot.addView(disconnectBtn)

        setContentView(setupRoot)
    }

    private fun startTodusService(phone: String, server: String) {
        val i = Intent(this, TodusService::class.java).apply {
            action = TodusService.ACTION_START
            putExtra(TodusService.KEY_PHONE, phone)
            putExtra(TodusService.KEY_SERVER, server)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(i)
        } else {
            startService(i)
        }
    }

    private fun openBrowser() {
        val browserRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF222222.toInt())
            setPadding(8, 8, 8, 8)
        }

        urlInput = EditText(this).apply {
            hint = "URL o búsqueda"
            textSize = 14f
            setSingleLine(true)
            setBackgroundColor(0xFFFFFFFF.toInt())
            setTextColor(0xFF000000.toInt())
            setPadding(12, 8, 12, 8)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val goBtn = Button(this).apply {
            text = "Ir"
            setOnClickListener {
                val u = urlInput.text.toString().trim()
                if (u.isNotEmpty()) {
                    val fullUrl = when {
                        u.startsWith("http://") || u.startsWith("https://") -> u
                        u.contains(".") && !u.contains(" ") -> "http://$u"
                        else -> "http://www.google.com/search?q=" + android.net.Uri.encode(u)
                    }
                    webView.loadUrl(fullUrl)
                }
            }
        }

        val reloadBtn = Button(this).apply {
            text = "⟳"
            setOnClickListener {
                webView.reload()
            }
        }

        val logBtn = Button(this).apply {
            text = "Log"
            setOnClickListener { toggleLog() }
        }

        topBar.addView(urlInput)
        topBar.addView(goBtn)
        topBar.addView(reloadBtn)
        topBar.addView(logBtn)

        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                userAgentString = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
            }
            webViewClient = TodusWebViewClient(
                muxProvider = { TodusService.mux },
                log = { msg -> TodusService.broadcastLog(msg) }
            )
        }

        logPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF1E1E1E.toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT)
            visibility = View.GONE
        }

        val logScroll = ScrollView(this)
        logView = TextView(this).apply {
            text = "=== LOG ToDus ===\n"
            textSize = 11f
            setTextColor(0xFF00FF00.toInt())
            setPadding(16, 16, 16, 16)
        }
        logScroll.addView(logView)
        logPanel.addView(logScroll)

        browserRoot.addView(topBar)
        browserRoot.addView(webView)
        browserRoot.addView(logPanel)
        setContentView(browserRoot)

        TodusService.addLogListener(logListener)

        if (TodusService.lastLog.isNotEmpty()) {
            logView.append(TodusService.lastLog + "\n")
        }
    }

    private fun toggleLog() {
        logVisible = !logVisible
        if (logVisible) {
            webView.visibility = View.GONE
            logPanel.visibility = View.VISIBLE
        } else {
            logPanel.visibility = View.GONE
            webView.visibility = View.VISIBLE
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        TodusService.removeLogListener(logListener)
    }
}
