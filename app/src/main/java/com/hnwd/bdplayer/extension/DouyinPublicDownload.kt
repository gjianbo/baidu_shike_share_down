package com.hnwd.bdplayer.extension

import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import org.json.JSONTokener

internal class DouyinPublicDownload(private val client: OkHttpClient = publicClient) {
    class Unavailable : IOException()
    class LowSpace : IOException()

    private val activeCall = AtomicReference<Call?>()
    @Volatile private var cancelled = false

    fun cancel() {
        cancelled = true
        activeCall.get()?.cancel()
    }

    fun download(
        url: String,
        directory: File,
        maxBytes: Long,
        isPlayable: (File) -> Boolean,
        progress: (Int) -> Unit,
    ): File {
        val id = resolveId(url.toHttpUrl())
        val visitor = requestVisitor()
        val page = request("https://www.iesdouyin.com/share/video/$id/".toHttpUrl())
            .header("Cookie", "ttwid=$visitor").build()
        val video = execute(page) { response ->
            val body = response.body ?: throw IOException("Empty Douyin response")
            val source = body.source()
            if (response.code != 200 || source.request(MAX_PAGE_BYTES + 1)) {
                throw IOException("Invalid Douyin share page")
            }
            parsePublicVideo(source.readUtf8(), id)
        }
        val title = video.title.lineSequence().firstOrNull().orEmpty()
            .replace(unsafeFileChars, "_").trim().take(60).ifBlank { "抖音视频" }
        val file = File(directory, "$title [$id].mp4")
        val partial = File(directory, "douyin.part")
        try {
            downloadMedia(video.url, partial, maxBytes, progress)
            if (cancelled) throw IOException("Cancelled")
            if (!isPlayable(partial)) throw IOException("Douyin media is missing video or audio")
            if (!partial.renameTo(file)) throw IOException("Unable to finalize Douyin file")
            return file
        } finally {
            partial.delete()
        }
    }

    private fun resolveId(firstUrl: HttpUrl): String {
        var url = firstUrl
        repeat(MAX_HOPS) {
            if (!url.isStandardHttps() || url.host !in shareHosts) {
                throw IOException("Unsupported Douyin share redirect")
            }
            val link = MediaLink.parse(url.toString())
            if (link?.site == Site.DOUYIN && url.host != "v.douyin.com") {
                return link.url.removeSuffix("/").substringAfterLast('/')
            }
            url = execute(request(url).build()) { response ->
                response.redirectTarget() ?: throw IOException("Douyin short link did not resolve")
            }
        }
        throw IOException("Too many Douyin share redirects")
    }

    private fun requestVisitor(): String {
        val registration = request(visitorUrl).post(visitorBody).build()
        return execute(registration) { response ->
            if (response.code != 200) throw IOException("Douyin guest registration failed")
            Cookie.parseAll(visitorUrl, response.headers)
                .firstOrNull { it.name == "ttwid" && it.value.isNotEmpty() }?.value
                ?: throw IOException("Missing Douyin guest identifier")
        }
    }

    private fun downloadMedia(start: HttpUrl, file: File, maxBytes: Long, progress: (Int) -> Unit) {
        var url = start
        repeat(MAX_HOPS) {
            if (!isMediaUrl(url)) throw IOException("Unsupported Douyin media host")
            val redirect = execute(request(url).build()) { response ->
                response.redirectTarget()?.let { return@execute it }
                val body = response.body ?: throw IOException("Empty Douyin media")
                val source = body.source()
                if (response.code != 200 || !source.request(12) || !source.buffer.rangeEquals(4, mp4Type)) {
                    throw IOException("Douyin media is not an MP4")
                }
                val expected = body.contentLength()
                if (expected > maxBytes) throw LowSpace()
                var bytes = 0L
                var lastPercent = 0
                progress(0)
                file.outputStream().buffered().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        if (cancelled) throw IOException("Cancelled")
                        val count = source.read(buffer)
                        if (count < 0) break
                        bytes += count
                        if (bytes > maxBytes) throw LowSpace()
                        output.write(buffer, 0, count)
                        if (expected > 0) {
                            val percent = (bytes.toDouble() * 100 / expected).toInt().coerceIn(0, 99)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                progress(percent)
                            }
                        }
                    }
                }
                if (expected >= 0 && bytes != expected) throw IOException("Truncated Douyin media")
                null
            }
            if (redirect == null) return
            url = redirect
        }
        throw IOException("Too many Douyin media redirects")
    }

    private fun request(url: HttpUrl) = Request.Builder().url(url).header("User-Agent", MOBILE_USER_AGENT)

    private fun <T> execute(request: Request, read: (Response) -> T): T {
        val call = client.newCall(request)
        activeCall.set(call)
        try {
            if (cancelled) throw IOException("Cancelled")
            return call.execute().use(read)
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }

    private fun Response.redirectTarget(): HttpUrl? {
        if (!isRedirect) return null
        return header("Location")?.let(request.url::resolve) ?: throw IOException("Invalid Douyin redirect")
    }

    internal data class PublicVideo(val url: HttpUrl, val title: String)

    companion object {
        private const val MAX_HOPS = 6
        private const val MAX_PAGE_BYTES = 1024L * 1024
        private const val MOBILE_USER_AGENT = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) " +
            "AppleWebKit/605.1.15 Mobile/15E148 Safari/604.1"
        private val publicClient = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
        private val mp4Type = "ftyp".encodeUtf8()
        private val shareHosts = setOf("v.douyin.com", "www.douyin.com", "douyin.com", "www.iesdouyin.com")
        private val routerData = Regex("""window\._ROUTER_DATA\s*=\s*""")
        private val unsafeFileChars = Regex("""[\p{Cntrl}/\\:*?"<>|]""")
        private val visitorUrl = "https://ttwid.bytedance.com/ttwid/union/register/".toHttpUrl()
        private val visitorBody = """{"region":"cn","aid":1768,"needFid":false,"service":"www.ixigua.com","migrate_info":{"ticket":"","source":"node"},"cbUrlProtocol":"https","union":true}"""
            .toRequestBody("application/json".toMediaType())

        private fun HttpUrl.isStandardHttps() =
            isHttps && port == 443 && username.isEmpty() && password.isEmpty()

        private fun isMediaUrl(url: HttpUrl) = url.isStandardHttps() &&
            (url.host == "aweme.snssdk.com" || url.host == "douyinvod.com" || url.host.endsWith(".douyinvod.com"))

        internal fun parsePublicVideo(html: String, id: String): PublicVideo {
            val start = routerData.find(html)?.range?.last?.plus(1) ?: throw IOException("Missing Douyin share data")
            val route = JSONTokener(html.substring(start)).nextValue() as? JSONObject
            val loaders = route?.optJSONObject("loaderData") ?: throw IOException("Missing Douyin loader data")
            var unavailable = false
            for (key in loaders.keys()) {
                val info = loaders.optJSONObject(key)?.optJSONObject("videoInfoRes") ?: continue
                val items = info.optJSONArray("item_list")
                if (items == null || items.length() == 0) {
                    unavailable = unavailable ||
                        info.optJSONArray("filter_list")?.toString()?.contains("\"SYSTEM_ITEM_NOT_EXIST\"") == true
                    continue
                }
                for (index in 0 until items.length()) {
                    val item = items.optJSONObject(index) ?: continue
                    if (item.optString("aweme_id") != id) continue
                    val urls = item.optJSONObject("video")?.optJSONObject("play_addr")?.optJSONArray("url_list")
                        ?: continue
                    for (urlIndex in 0 until urls.length()) {
                        val url = urls.optString(urlIndex).toHttpUrlOrNull() ?: continue
                        if (isMediaUrl(url)) return PublicVideo(url, item.optString("desc"))
                    }
                }
            }
            if (unavailable) throw Unavailable()
            throw IOException("No public Douyin playback URL")
        }
    }
}
