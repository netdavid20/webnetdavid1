package cu.todusweb

import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.webkit.URLUtil
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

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

    private val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
        override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
    })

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

        setupRoot.addView(TextView(this).apply { text = "ToDus Web"; textSize = 22f; setPadding(0, 0, 0, 16) })
        setupRoot.addView(TextView(this).apply { text = "Tu número ToDus:" })
        val phoneInput = EditText(this).apply { hint = "ej: 5353014198"; setText(prefs.getString(KEY_PHONE, "")) }
        setupRoot.addView(phoneInput)

        setupRoot.addView(TextView(this).apply { text = "Servidor ToDus:" })
        val serverInput = EditText(this).apply { setText(prefs.getString(KEY_SERVER, DEFAULT_SERVER)) }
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
                val i = Intent(this@MainActivity, TodusService::class.java).apply { action = TodusService.ACTION_STOP }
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
    }

    private fun openBrowser() {
        val browserRoot = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF222222.toInt())
            setPadding(8, 8, 8, 8)
        }

        urlInput = EditText(this).apply {
            hint = "URL o búsqueda"
            textSize = 14f; setSingleLine(true)
            setBackgroundColor(0xFFFFFFFF.toInt()); setTextColor(0xFF000000.toInt())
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
                        u.contains(".") && !u.contains(" ") -> "https://$u"
                        else -> "https://www.google.com/search?q=" + android.net.Uri.encode(u)
                    }
                    webView.loadUrl(fullUrl)
                }
            }
        }

        val reloadBtn = Button(this).apply { text = "⟳"; setOnClickListener { webView.reload() } }
        val logBtn = Button(this).apply { text = "Log"; setOnClickListener { toggleLog() } }

        topBar.addView(urlInput); topBar.addView(goBtn); topBar.addView(reloadBtn); topBar.addView(logBtn)

        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
                setSupportZoom(true); builtInZoomControls = true; displayZoomControls = false
                userAgentString = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
            }
            webViewClient = TodusWebViewClient(
                muxProvider = { TodusService.mux },
                log = { msg -> TodusService.broadcastLog(msg) }
            )
            setDownloadListener { url, userAgent, contentDisposition, mimetype, contentLength ->
                downloadFile(url, contentDisposition, mimetype, contentLength)
            }
        }

        logPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF1E1E1E.toInt())
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT)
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

        browserRoot.addView(topBar); browserRoot.addView(webView); browserRoot.addView(logPanel)
        setContentView(browserRoot)

        TodusService.addLogListener(logListener)
        if (TodusService.lastLog.isNotEmpty()) logView.append(TodusService.lastLog + "\n")
    }

    private fun downloadFile(url: String, disposition: String, mime: String, length: Long) {
        if (length > 20 * 1024 * 1024) {
            Toast.makeText(this, "❌ Archivo > 20 MB. ToDus no aguanta", Toast.LENGTH_LONG).show()
            return
        }
        Thread {
            try {
                val mux = TodusService.mux
                if (mux == null) {
                    runOnUiThread { Toast.makeText(this, "❌ Túnel no conectado", Toast.LENGTH_SHORT).show() }
                    return@Thread
                }
                val uri = URI(url)
                val host = uri.host ?: return@Thread
                val isHttps = uri.scheme.equals("https", true)
                val port = if (uri.port != -1) uri.port else if (isHttps) 443 else 80
                val path = (uri.rawPath ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")

                val stream = mux.open("$host:$port")
                if (!stream.waitOpened(15000)) {
                    runOnUiThread { Toast.makeText(this, "❌ Timeout túnel", Toast.LENGTH_SHORT).show() }
                    return@Thread
                }

                val rawIn = stream.inputStream()
                val rawOut = stream.outputStream()
                val (finalIn, finalOut) = if (isHttps) {
                    val sslCtx = SSLContext.getInstance("TLS")
                    sslCtx.init(null, trustAll, null)
                    val sslSocket = sslCtx.socketFactory.createSocket(
                        rawIn, rawOut, host, port, true
                    ) as SSLSocket
                    sslSocket.startHandshake()
                    Pair(sslSocket.inputStream, sslSocket.outputStream)
                } else Pair(rawIn, rawOut)

                val req = "GET $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\nUser-Agent: Mozilla/5.0\r\nAccept: */*\r\n\r\n"
                finalOut.write(req.toByteArray()); finalOut.flush()

                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0L
                while (true) {
                    val n = finalIn.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    total += n
                    if (total % (100 * 1024) < 8192) TodusService.broadcastLog("⬇️ ${total / 1024} KB")
                }
                mux.close(stream.id)

                val raw = out.toByteArray()
                val text = String(raw, Charsets.ISO_8859_1)
                val headerEnd = text.indexOf("\r\n\r\n")
                if (headerEnd < 0) return@Thread
                val body = raw.copyOfRange(headerEnd + 4, raw.size)

                val filename = URLUtil.guessFileName(url, disposition, mime)
                val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
                dir.mkdirs()
                val file = File(dir, filename)
                file.writeBytes(body)
                runOnUiThread { Toast.makeText(this, "✅ Guardado: ${file.absolutePath}", Toast.LENGTH_LONG).show() }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "❌ Error: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun toggleLog() {
        logVisible = !logVisible
        if (logVisible) { webView.visibility = View.GONE; logPanel.visibility = View.VISIBLE }
        else { logPanel.visibility = View.GONE; webView.visibility = View.VISIBLE }
    }

    override fun onDestroy() {
        super.onDestroy()
        TodusService.removeLogListener(logListener)
    }
}
