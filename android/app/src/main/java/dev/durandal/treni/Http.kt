package dev.durandal.treni

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Apps Script отвечает на POST перенаправлением, результат забираем обычным GET. */
fun httpPost(url: String, body: String): String {
    var connection = open(url)
    connection.requestMethod = "POST"
    connection.doOutput = true
    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
    val bytes = body.toByteArray()
    connection.setFixedLengthStreamingMode(bytes.size)
    connection.outputStream.use { it.write(bytes) }
    repeat(5) {
        when (val code = connection.responseCode) {
            200 -> return connection.inputStream.use { it.readBytes().decodeToString() }
            301, 302, 303, 307 -> {
                val next = URL(connection.url, connection.getHeaderField("Location") ?: throw IOException("302"))
                if (connection.url.protocol == "https" && next.protocol != "https") throw IOException("http")
                connection.disconnect()
                connection = open(next.toString())
            }
            else -> throw IOException("HTTP $code")
        }
    }
    throw IOException("Слишком много перенаправлений")
}

private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
    instanceFollowRedirects = false
    connectTimeout = 15_000
    readTimeout = 60_000
}
