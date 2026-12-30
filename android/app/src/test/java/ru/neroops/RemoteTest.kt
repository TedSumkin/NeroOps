package ru.neroops

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test
import ru.neroops.data.remote.*

internal fun sampleJson(): String =
    checkNotNull(RemoteTest::class.java.getResourceAsStream("/diary.json")).bufferedReader().use {
        it.readText()
    }

class RemoteTest {
    @Test
    fun acceptsRenewedCertificatesForSameHostButRejectsExpiredOrMismatchedOnes() = runBlocking {
        val authority = HeldCertificate.Builder().certificateAuthority(0).build()
        val trust =
            HandshakeCertificates.Builder().addTrustedCertificate(authority.certificate).build()
        val client =
            OkHttpClient.Builder()
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                .build()
        val now = System.currentTimeMillis()
        suspend fun connect(host: String, expires: Long) {
            val leaf =
                HeldCertificate.Builder()
                    .signedBy(authority)
                    .addSubjectAlternativeName(host)
                    .validityInterval(now - 120_000L, expires)
                    .build()
            val server = HandshakeCertificates.Builder().heldCertificate(leaf).build()
            MockWebServer().use {
                it.useHttps(server.sslSocketFactory(), false)
                it.enqueue(MockResponse().setBody("""{"status":"ok"}"""))
                val api = service(it.url("/").toString(), "tester", "synthetic", client)
                assertEquals("ok", api.health().checkedBody().status)
            }
        }
        connect("localhost", now + 120_000L)
        connect("localhost", now + 240_000L)
        for ((host, expiry) in
            listOf("localhost" to now - 60_000L, "invalid.example" to now + 120_000L)) {
            val error = runCatching { connect(host, expiry) }.exceptionOrNull()
            assertTrue(error is javax.net.ssl.SSLException)
            assertEquals(Action.HALT, failure(error!!).action)
        }
    }

    @Test
    fun requiresAnHttpsOriginWithoutPathUserInfoOrQuery() {
        assertEquals("https://example.org:8443", origin("  https://EXAMPLE.org:8443/ "))
        assertEquals("https://127.0.0.1", origin("https://127.0.0.1:443"))
        listOf(
                "http://host",
                "https://u:p@host",
                "https://host/x",
                "https://host/#id",
                "https://host/?q",
                "https://host/a/..",
                "https://host:0",
                "https://host:99999",
                "https://@host",
                "https://1.2.3.999",
                "https://host\\other",
                "",
            )
            .forEach {
                assertThrows(it, IllegalArgumentException::class.java) { origin(it) }
            }
    }

    @Test
    fun unknownResponseFieldsAndKindsSurvive() {
        val body = wire.decodeFromString<Bootstrap>(sampleJson().replace("\"note\"", "\"future\""))
        assertEquals("future", body.recent_entries.last().type)
        assertEquals(9, body.recent_entries.size)
        assertEquals("Europe/Moscow", body.timezone)
        assertTrue(body.writable)
        assertFalse(body.copy(capabilities = null).writable)
        assertFalse(body.copy(capabilities = Capabilities(true, false)).writable)
        assertEquals(9, body.entry_types.size)
    }

    @Test
    fun passwordStaysOnOriginalHostAndRedirectIsNotFollowed() = runBlocking {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val keys = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val http =
            OkHttpClient.Builder()
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                .build()
        MockWebServer().use { first ->
            MockWebServer().use { second ->
                first.useHttps(keys.sslSocketFactory(), false)
                second.useHttps(keys.sslSocketFactory(), false)
                first.enqueue(
                    MockResponse().setResponseCode(302).addHeader("Location", second.url("/"))
                )
                first.enqueue(MockResponse().setResponseCode(401).setBody("<html>Private</html>"))
                val api = service(origin(first.url("/").toString()), "dog", "test", http)
                assertEquals(302, api.health().code())
                assertEquals(401, api.health().code())
                val request = first.takeRequest(1, TimeUnit.SECONDS)!!
                assertEquals("/api/v1/health", request.path)
                assertEquals(Credentials.basic("dog", "test"), request.getHeader("Authorization"))
                assertEquals(0, second.requestCount)
            }
        }
    }
}
