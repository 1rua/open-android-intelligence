package com.openandroidintelligence.network

import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test

/** 真实TLS隔离服务器覆盖通用下载边界，不依赖旧协议、账号或签名请求。 */
class HttpsResourceClientTest {
    private val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
    private fun client(trust: Boolean = true): HttpsResourceClient {
        val trustStore = HandshakeCertificates.Builder().apply { if (trust) addTrustedCertificate(certificate.certificate) }.build()
        return HttpsResourceClient(OkHttpClient.Builder().sslSocketFactory(trustStore.sslSocketFactory(), trustStore.trustManager)
            .cookieJar(CookieJar.NO_COOKIES).build())
    }
    private suspend fun server(block: suspend (MockWebServer) -> Unit) {
        val server = MockWebServer()
        val keys = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        server.useHttps(keys.sslSocketFactory(), false)
        server.start()
        try { block(server) } finally { server.shutdown() }
    }
    private fun pin(): String = "sha256:" + MessageDigest.getInstance("SHA-256").digest(certificate.certificate.publicKey.encoded)
        .joinToString("") { "%02x".format(it) }

    @Test fun `真实TLS与匹配SPKI成功且不自动携带账号凭据`() = runBlocking {
        server { server ->
            server.enqueue(MockResponse().setBody("public-package").addHeader("Set-Cookie", "server-secret=one"))
            server.enqueue(MockResponse().setBody("next"))
            val client = client()
            assertEquals("public-package", client.exchange(server.url("/package").toString(), pins = setOf(pin())).body.decodeToString())
            client.exchange(server.url("/next").toString())
            repeat(2) {
                val request = server.takeRequest(2, TimeUnit.SECONDS)!!
                for (header in listOf("Authorization", "Cookie", "Proxy-Authorization", "X-OAI-Signature")) assertNull(request.getHeader(header))
            }
        }
    }
    @Test fun `证书不受信任主机名不匹配与pin错误分别拒绝`() = runBlocking {
        server { server ->
            server.enqueue(MockResponse().setBody("never"))
            assertTrue(runCatching { client(false).exchange(server.url("/").toString()) }.isFailure)
            server.enqueue(MockResponse().setBody("never"))
            assertTrue(runCatching { client().exchange(server.url("/").newBuilder().host("127.0.0.1").build().toString()) }.isFailure)
            server.enqueue(MockResponse().setBody("never"))
            assertTrue(runCatching { client().exchange(server.url("/").toString(), pins = setOf("sha256:" + "0".repeat(64))) }.isFailure)
        }
    }
    @Test fun `重定向不跟随且大小声明与实际分块均受限`() = runBlocking {
        server { server ->
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "https://elsewhere.example/private"))
            val redirect = client().exchange(server.url("/").toString())
            assertEquals(302, redirect.status)
            assertEquals("https://elsewhere.example/private", redirect.headers.single { it.first.equals("Location", true) }.second)
            assertEquals(1, server.requestCount)
            server.enqueue(MockResponse().setBody("too-large"))
            assertEquals("HTTPS_RESPONSE_TOO_LARGE", runCatching { client().exchange(server.url("/").toString(), maximumBytes = 3) }.exceptionOrNull()?.message)
            server.enqueue(MockResponse().setChunkedBody("overflow", 2))
            assertEquals("HTTPS_RESPONSE_TOO_LARGE", runCatching { client().exchange(server.url("/").toString(), maximumBytes = 3) }.exceptionOrNull()?.message)
            assertEquals(3, server.requestCount)
        }
    }
    @Test fun `重复响应头和无效pin格式不能静默折叠`() = runBlocking {
        server { server ->
            server.enqueue(MockResponse().setBody("a").addHeader("Content-Type", "text/plain").addHeader("Content-Type", "application/json"))
            assertEquals("HTTPS_RESPONSE_HEADERS_INVALID", runCatching { client().exchange(server.url("/").toString()) }.exceptionOrNull()?.message)
            assertTrue(runCatching { client().exchange(server.url("/").toString(), pins = setOf("sha1:abc")) }.isFailure)
            assertTrue(runCatching { client().exchange(server.url("/").toString(), headers = listOf("X-Test" to "first", "x-test" to "second")) }.isFailure)
            server.enqueue(MockResponse().setBody("pins"))
            assertEquals("pins", client().exchange(server.url("/").toString(), pins = setOf("sha256:" + "0".repeat(64), pin())).body.decodeToString())
        }
    }
    @Test fun `取消关闭在途调用且不接受明文或伪造host头`() = runBlocking {
        server { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val job = async { client().exchange(server.url("/").toString()) }
            withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(2, TimeUnit.SECONDS)) }
            withTimeout(2_000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
            assertTrue(runCatching { client().exchange("http://localhost/") }.isFailure)
            assertTrue(runCatching { client().exchange(server.url("/").toString(), headers = listOf("Host" to "foreign.example")) }.isFailure)
            assertTrue(runCatching { client().exchange(server.url("/").toString(), headers = listOf("X-Test" to "a\r\nb")) }.isFailure)
        }
    }
}
