package com.vasthread.webviewtv.server

import android.content.Context
import android.util.Log
import com.vasthread.webviewtv.playlist.PlaylistManager
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder

/**
 * 轻量局域网配置服务：
 * - 手机扫码打开配置页，可填外部订阅地址，也可上传 / 粘贴 m3u 内容
 * - 同时把当前列表以 /playlist.m3u 和 /playlist.json 托管出去，供其他设备订阅
 * 注意：ServerSocket 会监听设备的全部网卡，且当前没有鉴权，
 * 请只在可信的家庭局域网内使用，不要把端口映射到公网。
 */
object ConfigHttpServer {

    private const val TAG = "ConfigHttpServer"
    private const val BASE_PORT = 8088
    private const val PORT_TRIES = 6
    private const val MAX_BODY = 4 * 1024 * 1024

    @Volatile
    private var running = false

    @Volatile
    var address: String = ""
        private set

    private var appContext: Context? = null

    @Synchronized
    fun start(context: Context) {
        if (running) return
        appContext = context.applicationContext
        running = true
        Thread({ acceptLoop() }, "wvtv-config-server").apply { isDaemon = true }.start()
    }

    private fun acceptLoop() {
        var socket: ServerSocket? = null
        for (offset in 0 until PORT_TRIES) {
            try {
                socket = ServerSocket(BASE_PORT + offset)
                break
            } catch (e: Exception) {
                Log.w(TAG, "Port ${BASE_PORT + offset} is unavailable")
            }
        }
        if (socket == null) {
            running = false
            Log.e(TAG, "No available port for config server")
            return
        }
        address = "http://${lanIp() ?: "127.0.0.1"}:${socket.localPort}/"
        Log.i(TAG, "Config server started at $address")
        while (running) {
            try {
                val client = socket.accept()
                Thread({ handle(client) }, "wvtv-config-client").apply { isDaemon = true }.start()
            } catch (e: Exception) {
                if (running) Log.w(TAG, "Accept failed: ${e.message}")
            }
        }
    }

    private fun handle(socket: Socket) {
        socket.use { conn ->
            try {
                conn.soTimeout = 15000
                val input = conn.getInputStream().buffered()
                val requestLine = readAsciiLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0]
                val path = parts[1].substringBefore('?')

                val headers = HashMap<String, String>()
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    val index = line.indexOf(':')
                    if (index > 0) {
                        headers[line.substring(0, index).trim().lowercase()] = line.substring(index + 1).trim()
                    }
                }
                val length = headers["content-length"]?.toIntOrNull() ?: 0
                val body = if (length in 1..MAX_BODY) {
                    String(readFully(input, length), Charsets.UTF_8)
                } else {
                    ""
                }
                val result = route(method, path, body)
                respond(conn.getOutputStream(), result.first, result.second, result.third)
            } catch (e: Exception) {
                Log.w(TAG, "Handle error: ${e.message}")
            }
        }
    }

    private fun route(method: String, path: String, body: String): Triple<String, String, String> {
        return try {
            when {
                method == "GET" && (path == "/" || path == "/index.html") ->
                    Triple("200 OK", "text/html; charset=utf-8", configPage())
                method == "GET" && (path == "/playlist.m3u" || path == "/playlist.m3u8") ->
                    Triple("200 OK", "application/vnd.apple.mpegurl; charset=utf-8", PlaylistManager.currentM3u())
                method == "GET" && path == "/playlist.json" ->
                    Triple("200 OK", "application/json; charset=utf-8", PlaylistManager.currentJson())
                method == "GET" && path == "/api/status" ->
                    Triple("200 OK", "application/json; charset=utf-8", statusJson())
                method == "POST" && path == "/api/subscription" -> {
                    val url = formValue(body, "url").trim()
                    PlaylistManager.setPlaylistUrl(url)
                    Triple("200 OK", jsonType, ok(if (url.isBlank()) "已清除订阅地址" else "订阅地址已保存，正在拉取"))
                }
                method == "POST" && path == "/api/upload" -> {
                    val text = formValue(body, "content")
                    if (text.isBlank()) throw IllegalArgumentException("上传内容为空")
                    val count = PlaylistManager.importText(text)
                    Triple("200 OK", jsonType, ok("导入成功，共 $count 个频道"))
                }
                else -> Triple("404 Not Found", "text/plain; charset=utf-8", "not found")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Route error: ${e.message}")
            Triple("400 Bad Request", jsonType, err(e.message ?: "unknown error"))
        }
    }

    private const val jsonType = "application/json; charset=utf-8"

    private fun configPage(): String {
        val context = appContext
            ?: return "<html><body>service not ready</body></html>"
        val html = runCatching {
            context.assets.open("config.html").bufferedReader().use { it.readText() }
        }.getOrDefault("<html><body>config.html missing</body></html>")
        return html
            .replace("__ADDRESS__", address)
            .replace("__URL__", escapeHtml(PlaylistManager.getPlaylistUrl().ifBlank { "（未设置）" }))
            .replace("__COUNT__", PlaylistManager.channelCount().toString())
    }

    private fun statusJson(): String = buildString {
        append('{')
        append("\"address\":").append(quote(address)).append(',')
        append("\"url\":").append(quote(PlaylistManager.getPlaylistUrl())).append(',')
        append("\"count\":").append(PlaylistManager.channelCount())
        append('}')
    }

    private fun ok(message: String): String =
        "{\"ok\":true,\"msg\":${quote(message)}}"

    private fun err(message: String): String =
        "{\"ok\":false,\"msg\":${quote(message)}}"

    private fun quote(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", " ").replace("\r", " ") + "\""

    private fun escapeHtml(value: String): String =
        value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun formValue(body: String, key: String): String {
        body.split('&').forEach { pair ->
            val index = pair.indexOf('=')
            if (index > 0 && pair.substring(0, index) == key) {
                return runCatching {
                    URLDecoder.decode(pair.substring(index + 1), "UTF-8")
                }.getOrDefault("")
            }
        }
        return ""
    }

    private fun readAsciiLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val byte = input.read()
            if (byte == -1) return if (buffer.size() == 0) null else buffer.toString("US-ASCII")
            if (byte == 10) return buffer.toString("US-ASCII").trimEnd('\r')
            if (byte != 13) buffer.write(byte)
        }
    }

    private fun readFully(input: InputStream, length: Int): ByteArray {
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(buffer, offset, length - offset)
            if (count < 0) break
            offset += count
        }
        return if (offset == length) buffer else buffer.copyOf(offset)
    }

    private fun respond(out: OutputStream, status: String, type: String, content: String) {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status\r\n" +
                "Content-Type: $type\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun lanIp(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (interfaces.hasMoreElements()) {
                val addresses = interfaces.nextElement().inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is Inet4Address &&
                        !address.isLoopbackAddress &&
                        !address.isLinkLocalAddress
                    ) {
                        return address.hostAddress
                    }
                }
            }
            null
        } catch (e: Exception) {
            null
        }
    }
}
