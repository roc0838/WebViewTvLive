package com.vasthread.webviewtv.playlist

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * 裸流地址（live.php / m3u8 等）在 WebView 里直接 loadUrl 会被当成下载或白屏，
 * 这里统一包装成本地 asset 播放页，并把源站要求的 User-Agent 一并带过去。
 */
object StreamPage {

    const val ASSET_URL = "file:///android_asset/stream_player.html"
    private const val UTF8 = "UTF-8"

    fun isStreamPage(url: String?): Boolean = url != null && url.startsWith(ASSET_URL)

    fun build(streamUrl: String, userAgent: String, name: String): String {
        return "$ASSET_URL#u=${enc(streamUrl)}&ua=${enc(userAgent)}&n=${enc(name)}"
    }

    private fun enc(value: String): String = URLEncoder.encode(value, UTF8)

    fun param(pageUrl: String, key: String): String? {
        val hash = pageUrl.substringAfter('#', "")
        if (hash.isEmpty()) return null
        hash.split('&').forEach { pair ->
            val index = pair.indexOf('=')
            if (index > 0 && pair.substring(0, index) == key) {
                return runCatching { URLDecoder.decode(pair.substring(index + 1), UTF8) }.getOrNull()
            }
        }
        return null
    }

    fun streamUrl(pageUrl: String): String = param(pageUrl, "u") ?: ""
    fun userAgent(pageUrl: String): String = param(pageUrl, "ua") ?: ""

    /** 把内部频道列表还原成干净的 m3u，供局域网内其他设备订阅。 */
    fun toM3u(channels: List<Channel>): String {
        val sb = StringBuilder("#EXTM3U\n")
        channels.forEach { channel ->
            channel.urls.forEach { source ->
                val url = if (isStreamPage(source)) streamUrl(source) else source
                val ua = if (isStreamPage(source)) userAgent(source) else ""
                sb.append("#EXTINF:-1")
                if (channel.groupName.isNotBlank()) {
                    sb.append(" group-title=\"").append(escape(channel.groupName)).append('"')
                }
                if (ua.isNotBlank()) {
                    sb.append(" http-user-agent=\"").append(escape(ua)).append('"')
                }
                sb.append(',').append(escape(channel.name)).append('\n')
                sb.append(url).append('\n')
            }
        }
        return sb.toString()
    }

    private fun escape(value: String): String = value.replace("\"", "'").replace("\n", " ")
}
