package com.vasthread.webviewtv.playlist

import android.util.Log

/**
 * 把标准 m3u / m3u8 播放列表转换成 App 内部的频道列表。
 * 保留 group-title、http-user-agent 等属性，同名频道自动合并为多源。
 */
object M3uParser {

    private const val TAG = "M3uParser"
    private val ATTR_REGEX = Regex("([A-Za-z0-9_.-]+)\\s*=\\s*\"([^\"]*)\"")

    fun isM3u(text: String): Boolean {
        val head = text.trimStart().take(4096)
        return head.startsWith("#EXTM3U") || head.contains("#EXTINF")
    }

    fun isJsonPlaylist(text: String): Boolean = text.trimStart().startsWith("[")

    fun looksLikeUrlList(text: String): Boolean = text.trimStart().take(4096)
        .lineSequence()
        .any { line ->
            val value = line.trim()
            value.startsWith("http://", true) || value.startsWith("https://", true)
        }

    fun parse(text: String): List<Channel> {
        if (!text.contains("#EXTINF", ignoreCase = true)) return parsePlainUrls(text)
        val channels = LinkedHashMap<String, Channel>()
        var pendingName = ""
        var pendingGroup = ""
        var pendingUserAgent = ""
        var extGroup = ""

        text.lines().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEach
            when {
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    val attrs = HashMap<String, String>()
                    ATTR_REGEX.findAll(line).forEach {
                        attrs[it.groupValues[1].lowercase()] = it.groupValues[2]
                    }
                    pendingUserAgent = attrs["http-user-agent"] ?: ""
                    pendingGroup = (attrs["group-title"] ?: "").ifBlank { extGroup }
                    val comma = line.lastIndexOf(',')
                    val display = if (comma >= 0) line.substring(comma + 1).trim() else ""
                    pendingName = (attrs["tvg-name"] ?: "").takeIf { it.isNotBlank() }
                        ?: display.takeIf { it.isNotBlank() }
                        ?: (attrs["tvg-id"] ?: "").takeIf { it.isNotBlank() }
                        ?: "未命名频道"
                    extGroup = ""
                }
                line.startsWith("#EXTGRP", ignoreCase = true) -> {
                    extGroup = line.substringAfter(':', "").trim()
                }
                line.startsWith("#") -> Unit
                else -> {
                    if (pendingName.isBlank()) return@forEach
                    val group = pendingGroup.ifBlank { "未分组" }
                    val pageUrl = StreamPage.build(line, pendingUserAgent, pendingName)
                    val key = "$group|$pendingName"
                    val existing = channels[key]
                    if (existing == null) {
                        channels[key] = Channel(pendingName, group, listOf(pageUrl))
                    } else if (!existing.urls.contains(pageUrl)) {
                        existing.urls = existing.urls + pageUrl
                    }
                    pendingName = ""
                    pendingGroup = ""
                    pendingUserAgent = ""
                }
            }
        }
        Log.i(TAG, "Parsed ${channels.size} channels from playlist")
        return channels.values.toList()
    }

    /** 兼容没有 EXTINF 的纯文本源清单：每行一个流地址。 */
    private fun parsePlainUrls(text: String): List<Channel> {
        val channels = LinkedHashMap<String, Channel>()
        text.lines().map { it.trim() }
            .filter { it.startsWith("http://", true) || it.startsWith("https://", true) }
            .forEach { url ->
                val name = runCatching {
                    java.net.URI(url).query
                        ?.split('&')
                        ?.firstOrNull { it.startsWith("id=", true) }
                        ?.substring(3)
                }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: url.substringAfterLast('/').substringBefore('?').takeIf { it.isNotBlank() }
                    ?: "频道${channels.size + 1}"
                val key = "未分组|$name"
                val pageUrl = StreamPage.build(url, "", name)
                val existing = channels[key]
                if (existing == null) {
                    channels[key] = Channel(name, "未分组", listOf(pageUrl))
                } else if (!existing.urls.contains(pageUrl)) {
                    existing.urls = existing.urls + pageUrl
                }
            }
        Log.i(TAG, "Parsed ${channels.size} channels from plain url list")
        return channels.values.toList()
    }
}
