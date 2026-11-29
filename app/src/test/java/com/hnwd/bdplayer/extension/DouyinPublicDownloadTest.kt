package com.hnwd.bdplayer.extension

import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DouyinPublicDownloadTest {
    @get:Rule val temporary = TemporaryFolder()

    private val id = "7175710024721780003"
    private val videoUrl = "https://www.douyin.com/video/$id/"
    private val shortUrl = "https://v.douyin.com/abcd/"
    private val mediaUrl = "https://aweme.snssdk.com/aweme/v1/playwm/?video_id=test"
    private val cdnUrl = "https://v11-colds.douyinvod.com/video.mp4"
    private val mp4 = "\u0000\u0000\u0000\u0010ftypmp42\u0000\u0000\u0000\u0000".toByteArray()

    private fun page(media: String = mediaUrl, itemId: String = id) = """
        <script>window._ROUTER_DATA = {"loaderData":{"video_(id)/page":{"videoInfoRes":{
          "item_list":[{"aweme_id":"$itemId","desc":"题/目","video":{"play_addr":{"url_list":["$media"]}}}]
        }}}}</script>
    """.trimIndent()

    private fun response(request: Request, code: Int = 200, body: ByteArray = ByteArray(0),
                         headers: Map<String, String> = emptyMap()): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Test")
            .body(body.toResponseBody("application/octet-stream".toMediaType())).apply {
                headers.forEach { (key, value) -> header(key, value) }
            }.build()

    private fun downloader(handler: (Request) -> Response) = DouyinPublicDownload(
        OkHttpClient.Builder().followRedirects(false).addInterceptor { handler(it.request()) }.build(),
    )

    @Test
    fun resolvesShortLinkAndScopesVisitorCookieToSharePage() {
        val requests = mutableListOf<Request>()
        val client = downloader { request ->
            requests += request
            when (request.url.toString()) {
                shortUrl -> response(request, 302, headers = mapOf("Location" to "https://www.douyin.com/jingxuan?modal_id=$id"))
                mediaUrl -> response(request, 302, headers = mapOf("Location" to cdnUrl))
                cdnUrl -> response(request, body = mp4)
                else -> when (request.url.host) {
                    "ttwid.bytedance.com" -> response(request, headers = mapOf("Set-Cookie" to "ttwid=guest; Secure; Path=/"))
                    "www.iesdouyin.com" -> response(request, body = page().toByteArray())
                    else -> error("Unexpected request")
                }
            }
        }
        val folder = temporary.newFolder()
        val completed = client.download(shortUrl, folder, 1024, { it.readBytes().contentEquals(mp4) }) {}
        assertEquals("题_目 [$id].mp4", completed.name)
        assertArrayEquals(mp4, completed.readBytes())
        assertEquals(listOf(completed), folder.listFiles()!!.toList())
        assertEquals(listOf("www.iesdouyin.com"), requests.filter { it.header("Cookie") != null }.map { it.url.host })
    }

    @Test
    fun distinguishesAnUnavailableVideoFromAnEmptyGuestResponse() {
        val empty = """
            <script>window._ROUTER_DATA = {"loaderData":{"video":{"videoInfoRes":{
              "item_list":[],"filter_list":[{"reason":"SYSTEM_ITEM_NOT_EXIST"}]
            }}}}</script>
        """.trimIndent()
        assertThrows(DouyinPublicDownload.Unavailable::class.java) {
            DouyinPublicDownload.parsePublicVideo(empty, id)
        }
        assertThrows(IOException::class.java) {
            DouyinPublicDownload.parsePublicVideo(empty.replace("SYSTEM_ITEM_NOT_EXIST", "UNKNOWN"), id)
        }.also { assertTrue(it !is DouyinPublicDownload.Unavailable) }
        assertThrows(IOException::class.java) { DouyinPublicDownload.parsePublicVideo(page(itemId = "99999999"), id) }
    }

    @Test
    fun rejectsMediaRedirectOutsideAllowlist() {
        val folder = temporary.newFolder()
        val client = downloader { request ->
            when (request.url.host) {
                "ttwid.bytedance.com" -> response(request, headers = mapOf("Set-Cookie" to "ttwid=guest; Secure"))
                "www.iesdouyin.com" -> response(request, body = page().toByteArray())
                "aweme.snssdk.com" -> response(request, 302, headers = mapOf("Location" to "https://other.example/file"))
                else -> error("Redirect reached an unapproved host")
            }
        }
        assertThrows(IOException::class.java) { client.download(videoUrl, folder, 1024, { true }) {} }
        assertTrue(folder.listFiles()!!.isEmpty())
    }

    @Test
    fun cancellationRemovesPartialMedia() {
        val folder = temporary.newFolder()
        val client = downloader { request ->
            when (request.url.host) {
                "ttwid.bytedance.com" -> response(request, headers = mapOf("Set-Cookie" to "ttwid=guest; Secure"))
                "www.iesdouyin.com" -> response(request, body = page().toByteArray())
                "aweme.snssdk.com" -> response(request, body = mp4)
                else -> error("Unexpected request")
            }
        }
        assertThrows(IOException::class.java) {
            client.download(videoUrl, folder, 1024, { true }) { client.cancel() }
        }
        assertTrue(folder.listFiles()!!.isEmpty())
    }

    @Test
    fun rejectsAnMp4WithoutTheRequiredTracksBeforeDelivery() {
        val folder = temporary.newFolder()
        val client = downloader { request ->
            when (request.url.host) {
                "ttwid.bytedance.com" -> response(request, headers = mapOf("Set-Cookie" to "ttwid=guest; Secure"))
                "www.iesdouyin.com" -> response(request, body = page().toByteArray())
                "aweme.snssdk.com" -> response(request, body = mp4)
                else -> error("Unexpected request")
            }
        }
        assertThrows(IOException::class.java) {
            client.download(videoUrl, folder, 1024, { file ->
                assertArrayEquals(mp4, file.readBytes())
                false
            }) {}
        }
        assertTrue(folder.listFiles()!!.isEmpty())
    }
}
