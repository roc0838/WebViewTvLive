package com.vasthread.webviewtv.adapter

import com.vasthread.webviewtv.playlist.StreamPage

/**
 * 必须排在适配器列表最前面：流地址里可能含有与站点适配器同名的域名字符串，
 * 否则会被 YangshipinWebpageAdapter 之类的规则误匹配，导致播放检测失效。
 */
class StreamWebpageAdapter : CommonWebpageAdapter() {
    override fun isAdaptedUrl(url: String): Boolean = StreamPage.isStreamPage(url)
}
