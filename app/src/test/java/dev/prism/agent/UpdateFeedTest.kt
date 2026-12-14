package dev.prism.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLStreamHandler
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class UpdateFeedTest {
    private val feed = """{"stable":{"versionCode":9,"versionName":"0.6.1"},"beta":{"versionCode":12,"versionName":"0.7-beta"}}"""

    @Test fun comparesAndroidBuildsOnTheSelectedChannel() {
        assertEquals(ReleaseCheck("已是最新", true), UpdateFeed.result(feed, "stable", 9))
        assertEquals(ReleaseCheck("本机构建较新", true), UpdateFeed.result(feed, "stable", 10))
        assertEquals(ReleaseCheck("发现新版 0.7-beta", true), UpdateFeed.result(feed, "beta", 10))
    }

    @Test fun distinguishesAnEmptyChannelFromAMissingOrMalformedManifest() {
        assertEquals(ReleaseCheck("暂无发布", true), UpdateFeed.result("""{"beta":null}""", "beta", 9))
        for (invalid in listOf("{}", "[]", "<html>", """{"beta":{}}""", """{"beta":{"versionCode":0,"versionName":"test"}}""",
            """{"beta":{"versionCode":"11","versionName":"test"}}""", """{"beta":{"versionCode":11,"versionName":null}}""")) {
            assertFalse(invalid, UpdateFeed.result(invalid, "beta", 9).succeeded)
        }
    }

    @Test fun connectsOnlyToAnExplicitHttpsEndpoint() {
        assertNotNull(UpdateFeed.endpoint("https://example.org/prism/versions.json"))
        for (invalid in listOf("", "http://example.org/feed", "file:///tmp/feed", "https://user:password@example.org/feed")) {
            assertNull(invalid, UpdateFeed.endpoint(invalid))
        }
    }

    @Test fun verifiesHttpResponseBeforeComparingVersions() {
        fun fetch(status: Int, text: String = feed): ReleaseCheck {
            val url = URL(null, "https://example.org/prism/versions.json", object : URLStreamHandler() {
                override fun openConnection(url: URL) = object : HttpsURLConnection(url) {
                    override fun connect() = Unit
                    override fun disconnect() = Unit
                    override fun usingProxy() = false
                    override fun getCipherSuite() = ""
                    override fun getLocalCertificates(): Array<Certificate>? = null
                    override fun getServerCertificates() = emptyArray<Certificate>()
                    override fun getResponseCode() = if (status == 0) throw SocketTimeoutException() else status
                    override fun getInputStream() = ByteArrayInputStream(text.toByteArray())
                }
            })
            return UpdateFeed.fetch(url, "stable", 9)
        }
        assertEquals(ReleaseCheck("已是最新", true), fetch(200))
        assertEquals(ReleaseCheck("更新源拒绝访问"), fetch(403))
        assertEquals(ReleaseCheck("找不到更新清单"), fetch(404))
        assertEquals(ReleaseCheck("检查超时"), fetch(0))
        assertEquals(ReleaseCheck("发布清单过大"), fetch(200, " ".repeat(16_385)))
    }
}
