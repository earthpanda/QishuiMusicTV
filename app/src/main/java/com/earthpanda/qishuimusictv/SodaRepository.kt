package com.earthpanda.qishuimusictv

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

internal data class Artist(val id: String, val name: String, val image: String, val count: Int = 0)
internal data class Track(
    val id: String, val title: String, val artists: List<Artist>, val cover: String,
    val durationMs: Long, val vip: Boolean, val largeCover: String = cover,
) {
    val artistName: String get() = artists.joinToString(" / ") { it.name }.ifBlank { "未知歌手" }
}
internal data class Mode(val id: Long, val title: String, val image: String, val iconKey: String)
internal data class Chart(val id: String, val title: String, val subtitle: String, val cover: String = "")
internal data class SodaPlaylist(val id: String, val title: String, val count: Int, val cover: String, val creator: String = "")
internal data class SodaAlbum(val id: String, val title: String, val count: Int, val cover: String, val artist: String)
internal sealed class SodaSearchHit {
    data class Song(val value: Track) : SodaSearchHit()
    data class Singer(val value: Artist) : SodaSearchHit()
    data class Playlist(val value: SodaPlaylist) : SodaSearchHit()
    data class Album(val value: SodaAlbum) : SodaSearchHit()
}
internal data class SodaSearchResults(
    val top: List<SodaSearchHit>,
    val tracks: List<Track>, val artists: List<Artist>, val playlists: List<SodaPlaylist>, val albums: List<SodaAlbum>,
)
internal data class Stream(val urls: List<String>, val preview: Boolean?, val lyrics: String, val lyricOffsetMs: Long?, val durationMs: Long?)

/** Read-only public Soda endpoints. No other platform is used as a fallback. */
internal class SodaRepository {
    private data class Entry(val time: Long, val body: JSONObject)
    private val cache = ConcurrentHashMap<String, Entry>()
    private val base = "https://api.qishui.com/luna"
    private val params = "aid=386088&device_platform=web"
    private val alternateBase = "https://api5-lf.qishui.com/luna"
    val streamBases = listOf("https://beta-luna.douyin.com/luna", alternateBase, base)

    val charts = listOf(
        Chart("7036274230471712007", "热歌榜", "大家正在听"),
        Chart("7060812597884869927", "新歌榜", "发现近期新歌"),
        Chart("7061475546400005410", "欧美榜", "欧美热门音乐"),
        Chart("7415959718721494311", "音乐人歌曲榜", "发现音乐人"),
    )

    fun chart(id: String): List<Track> {
        val result = chartData(id)
        val ranks = result.optJSONArray("track_ranks") ?: error("榜单暂时不可用，请稍后重试")
        return (0 until ranks.length()).mapNotNull { index ->
            ranks.optJSONObject(index)?.optJSONObject("track")?.let(::track)
        }
    }

    fun chartInfo(chart: Chart): Chart {
        val data = chartData(chart.id)
        val style = data.optJSONObject("style")
        return Chart(chart.id, data.optString("title").ifBlank { chart.title },
            style?.optString("desc").orEmpty().ifBlank { chart.subtitle }, image(style?.optJSONObject("bg_url")))
    }

    private fun chartData(id: String): JSONObject {
        val chartId = encode(id)
        return catalog("chart", "/charts/$chartId", "/pc/charts/$chartId") { origin, path ->
            val chart = request("$origin$path?$params").optJSONObject("chart")
            chart?.takeIf { it.optString("id") == id && (it.optJSONArray("track_ranks")?.length() ?: 0) > 0 }
                ?: error("榜单暂时不可用")
        }
    }

    fun recommendations(): List<SodaPlaylist> = catalog("recommendations", "/pc/discover/mix", "/discover/mix") { origin, path ->
        val blocks = request("$origin$path?$params", "{}").optJSONArray("inner_block") ?: JSONArray()
        val result = mutableListOf<SodaPlaylist>()
        for (i in 0 until blocks.length()) {
            val resources = blocks.optJSONObject(i)?.optJSONArray("resources") ?: continue
            for (j in 0 until resources.length()) {
                val playlist = resources.optJSONObject(j)?.optJSONObject("entity")?.optJSONObject("playlist") ?: continue
                val id = playlist.optString("id")
                val title = playlist.optString("public_title").ifBlank { playlist.optString("title") }
                val cover = image(playlist.optJSONObject("url_cover"))
                if (id.isNotBlank() && title.isNotBlank() && cover.isNotBlank()) {
                    result += SodaPlaylist(id, title, playlist.optInt("count_tracks"), cover)
                }
            }
        }
        result.distinctBy { it.id }.also { if (it.isEmpty()) error("暂时没有推荐歌单") }
    }

    fun playlist(playlist: SodaPlaylist, cookie: String = ""): List<Track> =
        if (cookie.isBlank()) {
            catalog("playlist", "/pc/playlist/detail", "/playlist/detail") { origin, path ->
                playlist(playlist, origin + path, "")
            }
        } else playlist(playlist, "$base/pc/playlist/detail", cookie)

    private fun playlist(playlist: SodaPlaylist, endpoint: String, cookie: String): List<Track> {
        val result = mutableListOf<Track>()
        var cursor = "0"
        val seen = mutableSetOf<String>()
        repeat(10) {
            if (!seen.add(cursor)) return@repeat
            val response = request("$endpoint?$params&playlist_id=${encode(playlist.id)}&cursor=${encode(cursor)}&count=50&cnt=50", cacheable = cookie.isBlank(), cookie = cookie)
            val info = response.optJSONObject("playlist")
            if (info != null && info.optString("id") != playlist.id) error("歌单内容暂时无法读取，请稍后重试")
            val items = response.optJSONArray("media_resources") ?: run {
                if (info?.optString("id") == playlist.id && !response.optBoolean("has_more") &&
                    info.optInt("count_tracks", playlist.count) == 0) JSONArray()
                else error("歌单内容暂时无法读取，请稍后重试")
            }
            for (i in 0 until items.length()) {
                items.optJSONObject(i)?.optJSONObject("entity")?.optJSONObject("track_wrapper")
                    ?.optJSONObject("track")?.let(::track)?.let(result::add)
            }
            val next = response.optString("next_cursor")
            if (!response.optBoolean("has_more") || next.isBlank() || next == cursor) return result.distinctBy { it.id }
            cursor = next
        }
        return result.distinctBy { it.id }
    }

    fun modes(): List<Mode> = catalog("modes", "/pc/feed/mode", "/feed/mode") { origin, path ->
        val response = request("$origin$path?$params", "{}")
        val blocks = response.optJSONArray("feed_mode_block") ?: JSONArray()
        val result = mutableListOf<Mode>()
        for (i in 0 until blocks.length()) {
            val modes = blocks.optJSONObject(i)?.optJSONArray("feed_mode") ?: continue
            for (j in 0 until modes.length()) {
                val item = modes.optJSONObject(j) ?: continue
                val scene = item.optJSONObject("entity")?.optJSONObject("feed_scene_mode") ?: continue
                val id = scene.optLong("scene_mode_id", -1)
                val title = item.optString("text")
                if (id >= 0 && title.isNotBlank()) result += Mode(id, title, image(item.optJSONObject("url_info")), scene.optString("sub_queue_type"))
            }
        }
        result.distinctBy { it.id }.also { if (it.isEmpty()) error("听歌类型暂时不可用") }
    }

    fun feed(mode: Mode?): List<Track> = catalog("feed", "/pc/feed/song-tab") { origin, path ->
        val preference = if (mode == null) JSONObject().put("preference_mode", "recommend")
            else JSONObject().put("scene_mode_id", mode.id)
        val body = JSONObject().put("played_media", JSONArray()).put("is_first_request", true)
            .put("is_did_first_request", true).put("feed_counts", JSONObject().put("mix_session_count", 1))
            .put("feed_preference", preference).put("count", 20)
        val items = request("$origin$path?$params", body.toString(), cacheable = false)
            .optJSONArray("items") ?: error("歌曲暂时无法读取，请稍后重试")
        (0 until items.length()).mapNotNull { index ->
            items.optJSONObject(index)?.optJSONObject("entity")?.optJSONObject("track_wrapper")
                ?.optJSONObject("track")?.let(::track)
        }.distinctBy { it.id }
    }

    fun artistTracks(id: String): List<Track> = catalog("artist", "/pc/artists/${encode(id)}/tracks") { origin, path ->
        val response = request("$origin$path?$params&count=30&cursor=0")
        val items = response.optJSONArray("tracks") ?: error("歌手歌曲暂时无法读取，请稍后重试")
        (0 until items.length()).mapNotNull { items.optJSONObject(it)?.let(::track) }
    }

    fun search(keyword: String): SodaSearchResults {
        val groups = catalog("search", "/search/all", "/pc/search/all") { origin, path ->
            request("$origin$path?$params&q=${encode(keyword)}&cursor=0&count=20", cacheable = false)
                .optJSONArray("result_groups") ?: error("搜索暂时不可用，请稍后重试")
        }
        val tracks = mutableListOf<Track>()
        val artists = mutableListOf<Artist>()
        val playlists = mutableListOf<SodaPlaylist>()
        val albums = mutableListOf<SodaAlbum>()
        val top = mutableListOf<SodaSearchHit>()
        for (i in 0 until groups.length()) {
            val group = groups.optJSONObject(i) ?: continue
            val data = group.optJSONArray("data") ?: continue
            val isTop = group.optString("id") == "top_results"
            for (j in 0 until data.length()) {
                val entity = data.optJSONObject(j)?.optJSONObject("entity") ?: continue
                entity.optJSONObject("track")?.let(::track)?.let { item ->
                    tracks += item; if (isTop) top += SodaSearchHit.Song(item)
                }
                entity.optJSONObject("artist")?.let { item ->
                    val id = item.optString("id"); val name = item.optString("name")
                    if (id.isNotBlank() && name.isNotBlank()) Artist(id, name, image(item.optJSONObject("url_avatar")), item.optInt("count_tracks")).let {
                        artists += it; if (isTop) top += SodaSearchHit.Singer(it)
                    }
                }
                entity.optJSONObject("playlist")?.let { item ->
                    val id = item.optString("id"); val title = item.optString("public_title").ifBlank { item.optString("title") }
                    val owner = item.optJSONObject("owner")
                    val creator = owner?.optString("public_name").orEmpty().ifBlank { owner?.optString("nickname").orEmpty() }
                    if (id.isNotBlank() && title.isNotBlank()) SodaPlaylist(id, title, item.optInt("count_tracks"), image(item.optJSONObject("url_cover")), creator).let {
                        playlists += it; if (isTop) top += SodaSearchHit.Playlist(it)
                    }
                }
                entity.optJSONObject("album")?.let { item ->
                    val id = item.optString("id"); val title = item.optString("name")
                    val people = item.optJSONArray("artists") ?: JSONArray()
                    val names = (0 until people.length()).mapNotNull { people.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank) }
                    if (id.isNotBlank() && title.isNotBlank()) SodaAlbum(id, title, item.optInt("count_tracks"), image(item.optJSONObject("url_cover")), names.joinToString(" / ")).let {
                        albums += it; if (isTop) top += SodaSearchHit.Album(it)
                    }
                }
            }
        }
        return SodaSearchResults(top.distinct(), tracks.distinctBy { it.id }, artists.distinctBy { it.id },
            playlists.distinctBy { it.id }, albums.distinctBy { it.id })
    }

    fun albumTracks(id: String): List<Track> {
        val items = catalog("album", "/pc/albums/${encode(id)}", share = { sharedAlbumTracks(id) }) { origin, path ->
            request("$origin$path?$params").optJSONArray("tracks") ?: error("专辑暂时不可用，请稍后重试")
        }
        return (0 until items.length()).mapNotNull { items.optJSONObject(it)?.let(::track) }.distinctBy { it.id }
    }

    private fun sharedAlbumTracks(id: String): JSONArray {
        val html = requestText("https://music.douyin.com/qishui/share/album?album_id=${encode(id)}")
        val marker = "_ROUTER_DATA = "
        val start = html.indexOf(marker)
        if (start < 0) error("专辑暂时不可用，请稍后重试")
        val document = JSONTokener(html.substring(start + marker.length)).nextValue() as? JSONObject
        val page = document?.optJSONObject("loaderData")?.optJSONObject("album_page")
        if (page?.optJSONObject("albumInfo")?.optString("id") != id) error("专辑暂时不可用，请稍后重试")
        return page.optJSONArray("trackList") ?: error("专辑暂时不可用，请稍后重试")
    }

    fun stream(song: Track, origin: String): Stream {
        val data = request("$origin/h5/seo_track?track_id=${encode(song.id)}&device_platform=web", cacheable = false)
        val metadata = data.optJSONObject("seo_track")?.optJSONObject("track")
        if (metadata?.optString("id") != song.id) error("暂时无法获取播放信息")
        val player = data.optJSONObject("track_player") ?: error("暂时无法获取播放信息")
        val modelValue = player.opt("video_model")
        val model = when (modelValue) {
            is JSONObject -> modelValue
            is String -> runCatching { JSONObject(modelValue) }.getOrNull()
            else -> null
        } ?: error("暂时无法获取播放信息")
        if (model.optString("media_type") != "audio") error("暂不支持此内容")
        val videos = model.optJSONArray("video_list") ?: JSONArray()
        val urls = (0 until videos.length()).mapNotNull { videos.optJSONObject(it) }
            .filter { item ->
                val meta = item.optJSONObject("video_meta")
                item.optJSONObject("encrypt_info") == null && meta?.optJSONObject("encrypt_info") == null &&
                    item.optString("play_auth").isBlank()
            }
            .sortedByDescending { it.optJSONObject("video_meta")?.optLong("bitrate") ?: 0 }
            .flatMap { listOf(it.optString("main_url"), it.optString("backup_url")) }
            .filter { it.startsWith("https://") }
            .distinct()
        if (urls.isEmpty()) error("这首歌暂时无法播放")
        val seconds = model.optDouble("video_duration", 0.0)
        val audioDurationMs = (seconds * 1000).toLong().takeIf { it > 0 }
        val fullDurationMs = song.durationMs.takeIf { it > 0 } ?: metadata?.optLong("duration")?.takeIf { it > 0 }
        val preview = if (audioDurationMs != null && fullDurationMs != null) audioDurationMs < fullDurationMs - 5000 else null
        val audition = metadata?.optJSONObject("audition_info")
        val previewInfo = metadata?.optJSONObject("preview")
        val offset = when {
            preview == false -> 0L
            preview == true -> {
                val info = when {
                    audition?.has("start_time_ms") == true && audition.has("duration_ms") ->
                        audition.optLong("start_time_ms", -1) to audition.optLong("duration_ms", -1)
                    previewInfo?.has("start") == true && previewInfo.has("duration") ->
                        previewInfo.optLong("start", -1) to previewInfo.optLong("duration", -1)
                    else -> null
                }
                info?.first?.takeIf { start -> start >= 0 && info.second > 0 &&
                    kotlin.math.abs(info.second - audioDurationMs!!) <= 2000 && start + info.second <= fullDurationMs!! + 5000 }
            }
            else -> null
        }
        return Stream(urls, preview, data.optJSONObject("lyric")?.optString("content").orEmpty(), offset, audioDurationMs)
    }

    private fun <T> catalog(
        operation: String,
        path: String,
        alternatePath: String? = null,
        share: (() -> T)? = null,
        fetch: (String, String) -> T,
    ): T {
        try {
            return fetch(base, path)
        } catch (primary: Exception) {
            try {
                return fetch(alternateBase, path).also { Log.i("MusicCatalog", "operation=$operation source=alternate-host") }
            } catch (backup: Exception) {
                primary.addSuppressed(backup)
            }
            try {
                if (alternatePath != null) {
                    return fetch(base, alternatePath).also { Log.i("MusicCatalog", "operation=$operation source=alternate-path") }
                }
                if (share != null) return share().also { Log.i("MusicCatalog", "operation=$operation source=share") }
            } catch (backup: Exception) {
                primary.addSuppressed(backup)
            }
            throw primary
        }
    }

    private fun track(value: JSONObject): Track? {
        val id = value.optString("id")
        val title = value.optString("name")
        if (id.isBlank() || title.isBlank()) return null
        val array = value.optJSONArray("artists") ?: JSONArray()
        val artists = (0 until array.length()).mapNotNull { i ->
            val item = array.optJSONObject(i) ?: return@mapNotNull null
            val name = item.optString("name")
            if (name.isBlank()) null else Artist(item.optString("id"), name, image(item.optJSONObject("url_avatar")))
        }
        val cover = value.optJSONObject("album")?.optJSONObject("url_cover")
        return Track(id, title, artists, image(cover),
            value.optLong("duration"), value.optJSONObject("label_info")?.optBoolean("only_vip_playable") == true,
            largeCover = image(cover, 720))
    }

    private fun image(value: JSONObject?, size: Int = 300): String {
        if (value == null) return ""
        val uri = value.optString("uri")
        val root = value.optJSONArray("urls")?.optString(0).orEmpty()
        if (root.isBlank()) return ""
        if (uri.isBlank() || root.contains(uri) || !root.endsWith('/')) return root
        val template = value.optString("template_prefix")
        return if (template.isBlank()) "$root$uri~c5_${size}x${size}.jpg" else "$root$uri~$template-resize:$size:$size.jpg"
    }

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

    private fun request(url: String, body: String? = null, cacheable: Boolean = true, cookie: String = ""): JSONObject {
        val key = "$url|${body.orEmpty()}"
        val now = System.currentTimeMillis()
        cache[key]?.takeIf { cacheable && now - it.time < 5 * 60_000 }?.let { return it.body }
        val json = JSONObject(requestText(url, body, cookie))
        val status = json.optJSONObject("status_info")
        if (json.optInt("status_code", 0) != 0 || status?.optInt("status_code", 0)?.let { it != 0 } == true ||
            status?.optString("status_msg")?.startsWith("ERR_") == true
        ) error("服务暂时不可用，请稍后重试")
        if (cacheable) cache[key] = Entry(now, json)
        return json
    }

    private fun requestText(url: String, body: String? = null, cookie: String = ""): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 4_000
            connection.readTimeout = 6_000
            connection.setRequestProperty("User-Agent", "Mozilla/5.0")
            if (cookie.isNotBlank()) connection.setRequestProperty("Cookie", cookie)
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            if (connection.responseCode !in 200..299) error("网络请求失败，请稍后重试")
            val text = connection.inputStream.bufferedReader().use { it.readText() }
            if (text.isBlank()) error("服务暂时没有返回数据，请稍后重试")
            return text
        } finally {
            connection.disconnect()
        }
    }
}
