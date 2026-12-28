package cu.todusweb

import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.net.Socket
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class TodusWebViewClient(
    private val muxProvider: () -> TcpMux?,
    private val log: (String) -> Unit
) : WebViewClient() {

    companion object { private const val TAG = "TodusWebViewClient" }

    private val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
        override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
    })

    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
        if (request == null) return null
        val url = request.url.toString()
        if (!url.startsWith("http://") && !url.startsWith("https://")) return null

        val mux = muxProvider()
        if (mux == null) {
            Log.w(TAG, "mux null, no interceptado: $url")
            return null
        }

        val method = request.method ?: "GET"
        Log.d(TAG, "→ $method $url")

        return try {
            proxyRequest(mux, url, method, request.requestHeaders ?: emptyMap())
        } catch (e: Exception) {
            Log.e(TAG, "proxyRequest error", e)
            log("❌ ${e.message}")
            errorResp(502, "Error: ${e.message}")
        }
    }

    private fun proxyRequest(
        mux: TcpMux,
        url: String,
        method: String,
        headers: Map<String, String>
    ): WebResourceResponse {
        val uri = URI(url)
        val scheme = uri.scheme ?: "https"
        val host = uri.host ?: return errorResp(400, "Bad host")
        val isHttps = scheme.equals("https", true)
        val port = if (uri.port != -1) uri.port else if (isHttps) 443 else 80
        val path = (uri.rawPath ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")

        val stream = mux.open("$host:$port")
        if (!stream.waitOpened(15000)) {
            return errorResp(504, "Túnel timeout $host:$port")
        }

        val rawIn = stream.inputStream()
        val rawOut = stream.outputStream()

        val (finalIn, finalOut) = if (isHttps) {
            try {
                val sslCtx = SSLContext.getInstance("TLS")
                sslCtx.init(null, trustAll, null)
                // Crear un Socket "falso" usando PipedInputStream/PipedOutputStream
                val fakeSocket = object : Socket() {}
                val sslSocket = sslCtx.socketFactory.createSocket(
                    rawIn as InputStream,
                    rawOut as java.io.OutputStream,
                    host,
                    port,
                    true
                ) as SSLSocket
                // Nota: createSocket(InputStream, OutputStream, host, port, autoClose) es de SSLSocketFactory
                sslSocket.startHandshake()
                Pair(sslSocket.inputStream, sslSocket.outputStream)
            } catch (e: Exception) {
                log("❌ TLS handshake $host: ${e.message}")
                mux.close(stream.id)
                return errorResp(502, "TLS error: ${e.message}")
            }
        } else {
            Pair(rawIn, rawOut)
        }

        val reqBuilder = StringBuilder()
        reqBuilder.append("$method $path HTTP/1.1\r\n")
        reqBuilder.append("Host: $host\r\n")
        reqBuilder.append("Connection: close\r\n")
        reqBuilder.append("User-Agent: Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36\r\n")
        reqBuilder.append("Accept: text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8\r\n")
        reqBuilder.append("Accept-Language: es-ES,es;q=0.9,en;q=0.8\r\n")
        reqBuilder.append("Accept-Encoding: gzip, deflate\r\n")

        for ((k, v) in headers) {
            if (k.equals("host", true) || k.equals("connection", true) ||
                k.equals("accept-encoding", true) || k.equals("content-length", true) ||
                k.equals("user-agent", true)) continue
            reqBuilder.append("$k: $v\r\n")
        }
        reqBuilder.append("\r\n")

        finalOut.write(reqBuilder.toString().toByteArray())
        finalOut.flush()

        val responseBytes = readHttpResponse(finalIn)
        try { mux.close(stream.id) } catch (_: Exception) {}

        return parseHttpResponse(responseBytes, isHttps)
    }

    private fun readHttpResponse(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        try {
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                val s = out.toByteArray().toString(Charsets.ISO_8859_1)
                if (s.contains("\r\n\r\n")) {
                    val headerEnd = s.indexOf("\r\n\r\n") + 4
                    val body = s.substring(headerEnd)
                    val clMatch = Regex("Content-Length:\\s*(\\d+)", RegexOption.IGNORE_CASE).find(s)
                    if (clMatch != null) {
                        val cl = clMatch.groupValues[1].toInt()
                        if (body.toByteArray().size >= cl) break
                    } else if (s.contains("Transfer-Encoding: chunked", true)) {
                        if (body.endsWith("0\r\n\r\n")) break
                    } else if (body.contains("</html>", true) || body.length > 2 * 1024 * 1024) {
                        break
                    }
                }
            }
        } catch (_: Exception) {}
        return out.toByteArray()
    }

    private fun parseHttpResponse(raw: ByteArray, isHttps: Boolean): WebResourceResponse {
        val text = String(raw, Charsets.ISO_8859_1)
        val headerEnd = text.indexOf("\r\n\r\n")
        if (headerEnd < 0) return errorResp(502, "Sin headers HTTP")

        val headerPart = text.substring(0, headerEnd)
        val bodyPart = raw.copyOfRange(headerEnd + 4, raw.size)

        val lines = headerPart.split("\r\n")
        val statusLine = lines.firstOrNull() ?: "HTTP/1.1 200 OK"
        val parts = statusLine.split(" ")
        val statusCode = parts.getOrNull(1)?.toIntOrNull() ?: 200

        var mime = "text/html"
        var charset = "utf-8"
        var contentEncoding: String? = null
        var chunked = false
        val respHeaders = mutableMapOf<String, String>()

        for (line in lines.drop(1)) {
            val idx = line.indexOf(":")
            if (idx < 0) continue
            val k = line.substring(0, idx).trim()
            val v = line.substring(idx + 1).trim()
            when (k.lowercase()) {
                "content-type" -> {
                    val ctParts = v.split(";")
                    mime = ctParts[0].trim()
                    for (p in ctParts.drop(1)) {
                        val p2 = p.trim()
                        if (p2.lowercase().startsWith("charset=")) {
                            charset = p2.substring(8).trim().replace("\"", "")
                        }
                    }
                }
                "content-encoding" -> contentEncoding = v
                "transfer-encoding" -> chunked = v.contains("chunked", true)
                "content-length" -> respHeaders[k] = v
                "location" -> respHeaders[k] = v
                "set-cookie" -> respHeaders[k] = v
                "cache-control" -> respHeaders[k] = v
            }
        }

        var finalBody = bodyPart
        if (chunked) finalBody = dechunk(finalBody)

        when (contentEncoding?.lowercase()) {
            "gzip" -> try {
                finalBody = java.util.zip.GZIPInputStream(ByteArrayInputStream(finalBody)).readBytes()
            } catch (_: Exception) {}
            "deflate" -> try {
                finalBody = java.util.zip.InflaterInputStream(ByteArrayInputStream(finalBody)).readBytes()
            } catch (_: Exception) {}
        }

        return WebResourceResponse(
            mime, charset, statusCode, reasonPhrase(statusCode),
            respHeaders, ByteArrayInputStream(finalBody)
        )
    }

    private fun dechunk(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < data.size) {
            var j = i
            while (j < data.size - 1 && !(data[j] == '\r'.code.toByte() && data[j + 1] == '\n'.code.toByte())) j++
            val sizeStr = String(data, i, j - i, Charsets.ISO_8859_1).trim()
            val size = sizeStr.toIntOrNull(16) ?: break
            i = j + 2
            if (size == 0) break
            val end = minOf(i + size, data.size)
            out.write(data, i, end - i)
            i = end + 2
        }
        return out.toByteArray()
    }

    private fun errorResp(code: Int, msg: String): WebResourceResponse {
        return WebResourceResponse(
            "text/html", "utf-8", code, reasonPhrase(code),
            emptyMap(), ByteArrayInputStream(
                ("<html><body style='background:#111;color:#eee;font-family:sans-serif;padding:20px'>" +
                "<h2>$code ${reasonPhrase(code)}</h2><p>$msg</p></body></html>").toByteArray(Charsets.UTF_8)
            )
        )
    }

    private fun reasonPhrase(code: Int): String = when (code) {
        200 -> "OK"; 301 -> "Moved Permanently"; 302 -> "Found"
        400 -> "Bad Request"; 403 -> "Forbidden"; 404 -> "Not Found"
        500 -> "Internal Server Error"; 502 -> "Bad Gateway"; 504 -> "Gateway Timeout"
        else -> "OK"
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        super.onPageFinished(view, url)
        log("✔ Página: $url")
    }
}
