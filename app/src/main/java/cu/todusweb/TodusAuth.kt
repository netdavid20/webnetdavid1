package cu.todusweb

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

class TodusAuth {
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val jwtRegex = Pattern.compile("eyJ[a-zA-Z0-9_-]+\\.[a-zA-Z0-9_-]+\\.[a-zA-Z0-9_-]+")
    private val phoneSecret = "fake1234567890abcdef12345678"

    fun normalizePhone(phone: String): String {
        val cleaned = phone.filter { it.isDigit() }
        return when {
            cleaned.length == 10 && cleaned.startsWith("53") -> cleaned
            cleaned.length == 12 && cleaned.startsWith("53") -> cleaned.substring(2)
            else -> cleaned
        }
    }

    private fun varint(v: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var n = v
        while (n > 0x7F) {
            out.write(((n and 0x7F) or 0x80).toInt())
            n = n ushr 7
        }
        out.write((n and 0x7F).toInt())
        return out.toByteArray()
    }

    private fun sf(field: Int, value: String): ByteArray {
        val data = value.toByteArray(Charsets.UTF_8)
        val tag = ((field shl 3) or 2).toByte()
        val out = ByteArrayOutputStream()
        out.write(tag.toInt())
        out.write(varint(data.size.toLong()))
        out.write(data)
        return out.toByteArray()
    }

    fun login(phone: String): String {
        val p = normalizePhone(phone)
        val body = sf(1, p) + sf(2, phoneSecret)

        val request = Request.Builder()
            .url("https://auth.todus.cu/v2/auth/token")
            .post(body.toRequestBody("application/octet-stream".toMediaType()))
            .header("user-agent", "ToDus 2.1.1")
            .build()

        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw RuntimeException("login HTTP ${resp.code}: ${resp.body?.string()}")
            }
            val raw = resp.body?.bytes() ?: throw RuntimeException("empty body")
            val text = String(raw, Charsets.ISO_8859_1)
            val m = jwtRegex.matcher(text)
            if (!m.find()) {
                throw RuntimeException("JWT no encontrado: ${text.take(200)}")
            }
            return m.group() ?: throw RuntimeException("JWT null")
        }
    }
}
