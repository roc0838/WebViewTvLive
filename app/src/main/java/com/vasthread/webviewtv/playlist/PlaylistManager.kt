package com.vasthread.webviewtv.playlist

import android.util.Log
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import com.vasthread.webviewtv.misc.application
import com.vasthread.webviewtv.misc.preference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

object PlaylistManager {

    private const val TAG = "PlaylistManager"
    private const val CACHE_EXPIRATION_MS = 24 * 60 * 60 * 1000L
    private const val KEY_PLAYLIST_URL = "playlist_url"
    private const val KEY_LAST_UPDATE = "last_update"
    private const val UPDATE_RETRY_DELAY = 10 * 1000L

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private val gson = GsonBuilder().setPrettyPrinting().create()!!
    private val jsonTypeToken = object : TypeToken<List<Channel>>() {}
    private val playlistFile = File(application.filesDir, "playlist.json")
    private val sourceFile = File(application.filesDir, "playlist_source.txt")

    // 不预置任何第三方源，订阅地址一律由使用者自行配置
    private val builtInPlaylists = listOf<Pair<String, String>>()

    var onPlaylistChange: ((Playlist) -> Unit)? = null
    var onUpdatePlaylistJobStateChange: ((Boolean) -> Unit)? = null
    private var updatePlaylistJob: Job? = null
    private var isUpdating = false
        set(value) {
            field = value
            onUpdatePlaylistJobStateChange?.invoke(value)
        }

    fun getBuiltInPlaylists() = builtInPlaylists

    fun setPlaylistUrl(url: String) {
        preference.edit()
            .putString(KEY_PLAYLIST_URL, url.trim())
            .putLong(KEY_LAST_UPDATE, 0)
            .apply()
        requestUpdatePlaylist()
    }

    fun getPlaylistUrl(): String = preference.getString(KEY_PLAYLIST_URL, "") ?: ""

    fun setLastUpdate(time: Long, requestUpdate: Boolean = false) {
        preference.edit().putLong(KEY_LAST_UPDATE, time).apply()
        if (requestUpdate) requestUpdatePlaylist()
    }

    private fun requestUpdatePlaylist() {
        val url = getPlaylistUrl()
        if (url.isBlank()) {
            Log.i(TAG, "No playlist url configured, skip update.")
            return
        }
        val lastJobCompleted = updatePlaylistJob?.isCompleted
        if (lastJobCompleted != null && !lastJobCompleted) {
            Log.i(TAG, "A job is executing, ignore!")
            return
        }
        updatePlaylistJob = CoroutineScope(Dispatchers.IO).launch {
            var times = 0
            val needUpdate = {
                System.currentTimeMillis() - preference.getLong(KEY_LAST_UPDATE, 0L) > CACHE_EXPIRATION_MS
            }
            isUpdating = true
            while (needUpdate()) {
                ++times
                Log.i(TAG, "Updating playlist... times=$times")
                try {
                    val request = Request.Builder().url(getPlaylistUrl()).get().build()
                    val response = client.newCall(request).execute()
                    if (!response.isSuccessful) throw Exception("Response code ${response.code}")
                    val remote = response.body!!.string()
                    applySource(remote, saveOriginal = true)
                    setLastUpdate(System.currentTimeMillis())
                    Log.i(TAG, "Update playlist successfully.")
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "Cannot update playlist, reason: ${e.message}")
                }
                if (needUpdate()) delay(UPDATE_RETRY_DELAY)
            }
            isUpdating = false
        }
    }

    /** 外部订阅或扫码上传的内容可以是内部频道 JSON，也可以是标准 m3u / m3u8。 */
    private fun normalize(text: String): String {
        val trimmed = text.trimStart()
        if (M3uParser.isJsonPlaylist(trimmed)) {
            val channels: List<Channel> = gson.fromJson(text, jsonTypeToken)
                ?: throw IllegalArgumentException("频道 JSON 解析结果为空")
            return gson.toJson(channels)
        }
        if (M3uParser.isM3u(trimmed) || M3uParser.looksLikeUrlList(trimmed)) {
            val channels = M3uParser.parse(text)
            if (channels.isEmpty()) throw IllegalArgumentException("播放列表里没有可用频道")
            return gson.toJson(channels)
        }
        throw IllegalArgumentException("不支持的列表格式：既不是 m3u 也不是频道 JSON")
    }

    /** 扫码上传 / 粘贴导入，立即生效并写成本地列表。 */
    @Synchronized
    fun importText(text: String): Int {
        val normalized = normalize(text)
        val channels: List<Channel> = gson.fromJson(normalized, jsonTypeToken) ?: emptyList()
        sourceFile.writeText(text)
        playlistFile.writeText(normalized)
        setLastUpdate(System.currentTimeMillis())
        onPlaylistChange?.invoke(Playlist.createFromAllChannels("default", channels))
        Log.i(TAG, "Imported ${channels.size} channels")
        return channels.size
    }

    private fun applySource(text: String, saveOriginal: Boolean) {
        val normalized = normalize(text)
        val local = runCatching { playlistFile.readText() }.getOrNull()
        if (saveOriginal) sourceFile.writeText(text)
        if (normalized != local) {
            playlistFile.writeText(normalized)
            val channels: List<Channel> = gson.fromJson(normalized, jsonTypeToken) ?: emptyList()
            onPlaylistChange?.invoke(Playlist.createFromAllChannels("default", channels))
        }
    }

    fun createPlaylistFromJson(json: String): Playlist {
        val channels: List<Channel> = gson.fromJson(json, jsonTypeToken) ?: emptyList()
        return Playlist.createFromAllChannels("default", channels)
    }

    fun loadPlaylist(): Playlist {
        return try {
            createPlaylistFromJson(playlistFile.readText())
        } catch (e: Exception) {
            Log.w(TAG, "Cannot load playlist, reason: ${e.message}")
            setLastUpdate(0L)
            createPlaylistFromJson("[]")
        } finally {
            requestUpdatePlaylist()
        }
    }

    fun channelCount(): Int = try {
        createPlaylistFromJson(playlistFile.readText()).getAllChannels().size
    } catch (e: Exception) {
        0
    }

    fun currentJson(): String = runCatching { playlistFile.readText() }.getOrDefault("[]")

    /** 自动托管：把当前列表还原成标准 m3u 供局域网内其他设备订阅。 */
    fun currentM3u(): String {
        val original = runCatching { sourceFile.readText() }.getOrNull()
        if (!original.isNullOrBlank() && M3uParser.isM3u(original)) return original
        return try {
            StreamPage.toM3u(createPlaylistFromJson(playlistFile.readText()).getAllChannels())
        } catch (e: Exception) {
            "#EXTM3U\n"
        }
    }
}
