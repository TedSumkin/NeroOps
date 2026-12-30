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
import ru.neroops.feature.*

class ExercisesTest {
    private val pet = "575badbc-bca5-4263-9161-60e5087a8a77"
    private val id = "32574832-4bb1-47c1-a3db-b7f31395bea6"
    private val links = listOf("https://video.example/watch?v=2", "https://example.org/рядом#шаг-2")

    @Test
    fun sharesVideoAddressRulesWithTheWebAndApi() {
        val json = checkNotNull(javaClass.getResourceAsStream("/exercise_urls.json"))
            .bufferedReader().use { it.readText() }
        val examples = wire.decodeFromString<Map<String, Boolean>>(json)
        val actual = examples.keys.associateWith { videoHost(it) != null }
        assertEquals(examples, actual)
    }

    @Test
    fun validatesNamesVideoLinksAndCurrentDiary() {
        val item = Exercise(id, pet, "Рядом, шаг", links, 1)
        assertEquals(item, item.checkedFor(pet))
        assertThrows(IllegalArgumentException::class.java) { item.checkedFor(id) }
        assertThrows(IllegalArgumentException::class.java) { item.copy(name = " ").checkedFor(pet) }
        assertThrows(IllegalArgumentException::class.java) {
            item.copy(videos = links + links).checkedFor(pet)
        }
        assertEquals(emptyList<String>(), exerciseDraft(pet, " Рядом ", "").videos)
        assertEquals(links, exerciseDraft(pet, " Рядом ", links.joinToString("\n")).videos)
        for (bad in
            listOf(
                "http://example.org",
                "https://u:p@example.org",
                "https:///x",
                "https://host:0",
                "javascript:alert(1)",
                "https://a\\b.example",
                "https://a.test/hi there",
                "intent://video",
            )) {
            assertThrows(bad, IllegalArgumentException::class.java) {
                exerciseDraft(pet, "Сидеть", bad)
            }
        }
    }

    @Test
    fun trainingKeepsManualCommandsAndTheWholeNameIncludingComma() {
        val name = "Рядом, шаг"
        val once = appendExercise("Лежать", name)
        assertEquals(once, appendExercise(once, name))
        assertEquals(
            """["Лежать","Рядом, шаг"]""",
            buildPayload("training", mapOf("duration_minutes" to "8", "commands" to once))[
                    "commands"]
                .toString(),
        )
    }

    @Test
    fun protectedApiSendsVersionOnEditAndDelete() = runBlocking {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val trust =
            HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val tls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val http =
            OkHttpClient.Builder()
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                .build()
        MockWebServer().use { host ->
            host.useHttps(tls.sslSocketFactory(), false)
            val api = service(host.url("/").toString(), "tester", "synthetic", http)
            val item = Exercise(id, pet, "Рядом", links, 1)
            val body = ExerciseDraft(pet, item.name, links)
            host.enqueue(MockResponse().setBody(wire.encodeToString(listOf(item))))
            host.enqueue(MockResponse().setResponseCode(201).setBody(wire.encodeToString(item)))
            host.enqueue(MockResponse().setBody(wire.encodeToString(item.copy(version = 2))))
            host.enqueue(MockResponse().setResponseCode(204))
            assertEquals(listOf(item), api.exercises().checkedBody())
            assertEquals(item, api.addExercise(body).checkedBody())
            assertEquals(2, api.updateExercise(id, "\"1\"", body).checkedBody().version)
            api.removeExercise(id, "\"2\"").checkStatus()
            assertEquals("/api/v1/exercises", host.takeRequest().path)
            assertEquals("POST", host.takeRequest().method)
            val edit = host.takeRequest()
            assertEquals("PUT", edit.method)
            assertEquals("/api/v1/exercises/$id", edit.path)
            assertEquals("\"1\"", edit.getHeader("If-Match"))
            val delete = host.takeRequest()
            assertEquals("DELETE", delete.method)
            assertEquals("\"2\"", delete.getHeader("If-Match"))
            val account = service(host.url("/").toString(), "person@example.org", "token", http, bearer = true)
            host.enqueue(MockResponse().setBody(wire.encodeToString(listOf(item))))
            host.enqueue(MockResponse().setBody("archive"))
            assertEquals(listOf(item), account.exercises().checkedBody())
            assertEquals("Bearer token", host.takeRequest().getHeader("Authorization"))
            account.export().checkedBody().close()
            val export = host.takeRequest()
            assertEquals("/api/v1/export?include_exercises=true", export.path)
            assertEquals("Bearer token", export.getHeader("Authorization"))
        }
    }
}
