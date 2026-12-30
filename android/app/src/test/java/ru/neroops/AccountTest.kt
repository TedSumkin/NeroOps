package ru.neroops

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test
import ru.neroops.data.remote.*

class AccountTest {
    @Test
    fun releaseUpgradeDriverLinksToLegacyServiceAndItsDefaultArgumentBridge() {
        // The same androidTestRelease driver runs before and after the update.
        val api = Class.forName("ru.neroops.data.remote.DiaryApiKt")
        val args =
            arrayOf(
                String::class.java,
                String::class.java,
                String::class.java,
                OkHttpClient::class.java,
            )
        assertEquals(DiaryApi::class.java, api.getMethod("service", *args).returnType)
        assertEquals(
            DiaryApi::class.java,
            api.getMethod(
                    "service\$default",
                    *args,
                    Integer.TYPE,
                    Any::class.java,
                )
                .returnType,
        )
    }

    @Test
    fun usesMailProofThenOnlySessionTokenForTheDiary() = runBlocking {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val keys = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val http =
            OkHttpClient.Builder()
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                .build()
        MockWebServer().use { server ->
            server.useHttps(keys.sslSocketFactory(), false)
            val root = server.url("/").toString()
            val api = accountService(root, http)
            val email = "new@example.org"
            val password = "synthetic test pass"
            server.enqueue(MockResponse().setResponseCode(202))
            api.email("register", mapOf("email" to email)).checkStatus()
            val sent = server.takeRequest()
            assertEquals("/api/v1/auth/register", sent.path)
            assertEquals("android", sent.getHeader("X-NeroOps-Client"))
            assertNull(sent.getHeader("Authorization"))
            assertFalse(sent.body.readUtf8().contains(password))
            server.enqueue(
                MockResponse()
                    .setBody("""{"email":"$email","token":"test-session","expires":2147483647}""")
            )
            val token = api.login(mapOf("email" to email, "password" to password)).checkedBody()
            assertEquals("/api/v1/auth/login", server.takeRequest().path)
            var rejected = 0
            val diary =
                service(
                    root,
                    email,
                    token.token,
                    http,
                    bearer = true,
                    onUnauthorized = { rejected++ },
                )
            server.enqueue(MockResponse().setBody(sampleJson()))
            diary.bootstrap().checkedBody()
            val read = server.takeRequest()
            assertEquals("Bearer test-session", read.getHeader("Authorization"))
            assertFalse(read.headers.toString().contains(password))
            server.enqueue(MockResponse().setResponseCode(204))
            diary.account("revoke-all", emptyMap()).checkStatus()
            val revoke = server.takeRequest()
            assertEquals("/api/v1/auth/revoke-all", revoke.path)
            assertEquals("Bearer test-session", revoke.getHeader("Authorization"))
            assertEquals("android", revoke.getHeader("X-NeroOps-Client"))
            server.enqueue(MockResponse().setResponseCode(400))
            diary.account("change-password", emptyMap())
            assertEquals(0, rejected)
            server.enqueue(MockResponse().setResponseCode(401))
            diary.bootstrap()
            assertEquals(1, rejected)
            server.enqueue(MockResponse().setResponseCode(401))
            diary.account("change-password", emptyMap())
            assertEquals(2, rejected)
        }
    }
}
