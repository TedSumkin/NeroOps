package ru.neroops

import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test
import ru.neroops.data.local.*
import ru.neroops.data.remote.*
import ru.neroops.data.sync.*

class RecoveryTest {
    private val original = wire.decodeFromString<Bootstrap>(sampleJson()).recent_entries.last()
    private val op = Operation("test", original.id, Change.CREATE, wire.encodeToString(original))

    private fun scenario(block: suspend (MockWebServer, DiaryApi) -> Unit) = runBlocking {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val server = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val ca = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val http =
            OkHttpClient.Builder().sslSocketFactory(ca.sslSocketFactory(), ca.trustManager).build()
        MockWebServer().use { mock ->
            mock.useHttps(server.sslSocketFactory(), false)
            block(mock, service(mock.url("/").toString(), "tester", "synthetic", http))
        }
    }

    private fun entry(item: Entry = original) =
        MockResponse()
            .addHeader("Content-Type", "application/json")
            .setBody(wire.encodeToString(item))

    @Test
    fun lostPostResponseIsRecoveredWithoutSecondPost() = scenario { server, api ->
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(entry())
        val first = runCatching { deliver(api, op, null) }.exceptionOrNull()
        assertTrue(first is IOException)
        val result = deliver(api, op.copy(phase = Phase.SENDING, uncertain = true), null)
        assertEquals(original, result.entry)
        assertEquals(2, server.requestCount)
        val post = server.takeRequest()
        assertEquals("POST", post.method)
        assertFalse(post.body.readUtf8().contains("version"))
        assertEquals("GET", server.takeRequest().method)
    }

    @Test
    fun missingAfterInterruptedCreateHonoursServerTombstone() = scenario { server, api ->
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(410))
        val problem = runCatching {
            deliver(api, op.copy(uncertain = true), null)
        }.exceptionOrNull()
        assertEquals(410, (problem as ApiProblem).code)
        assertEquals("GET", server.takeRequest().method)
        assertEquals("POST", server.takeRequest().method)
    }

    @Test
    fun interruptedEditAndDeleteAreCheckedBeforeReplay() = scenario { server, api ->
        val edit = op.copy(kind = Change.EDIT, uncertain = true, baseVersion = 1)
        server.enqueue(entry(original.copy(version = 2)))
        assertEquals(2L, deliver(api, edit, null).entry!!.version)
        server.enqueue(entry(original.copy(version = 2, note = "В браузере")))
        val conflict = runCatching { deliver(api, edit, null) }.exceptionOrNull()
        assertEquals(Action.CONFLICT, failure(checkNotNull(conflict)).action)
        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(deliver(api, edit.copy(kind = Change.DELETE), null).entry)
        repeat(3) { assertEquals("GET", server.takeRequest().method) }
    }

    @Test
    fun staleEditKeepsServerVersionAndUsesOriginalIfMatch() = scenario { server, api ->
        server.enqueue(MockResponse().setResponseCode(412))
        val problem = runCatching {
            deliver(api, op.copy(kind = Change.EDIT, baseVersion = 2), null)
        }.exceptionOrNull()
        assertEquals(412, (problem as ApiProblem).code)
        assertEquals("\"2\"", server.takeRequest().getHeader("If-Match"))
    }
}
