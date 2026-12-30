package ru.neroops

import java.io.IOException
import javax.net.ssl.SSLHandshakeException
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Response
import ru.neroops.data.remote.*

class FailureTest {
    @Test
    fun mapsHttpErrorsWithoutEchoingPrivateInputsOrProxyHtml() {
        for (code in listOf(400, 413, 422, 401, 403, 404, 409, 410, 412, 428, 429, 502)) {
            val raw =
                if (code == 422)
                    """{"detail":[{"loc":["body","payload","dose"],"input":"secret"}]}"""
                else "<html>secret</html>"
            val response = Response.error<Entry>(code, raw.toResponseBody())
            val error = assertThrows(ApiProblem::class.java) { response.checkedBody() }
            assertEquals(code, error.code)
            assertFalse(error.message!!.contains("secret"))
            assertFalse(error.message!!.contains("html"))
            if (code == 422) assertTrue(error.message!!.contains("доз", ignoreCase = true))
            when (code) {
                401,
                403 -> assertEquals(Action.HALT, error.action)
                404,
                409,
                410,
                412,
                428 -> assertEquals(Action.CONFLICT, error.action)
                400,
                413,
                422 -> assertEquals(Action.CORRECT, error.action)
                else -> assertEquals(Action.RETRY, error.action)
            }
        }
        assertEquals(Action.HALT, failure(SSLHandshakeException("secret")).action)
        assertEquals(Action.RETRY, failure(IOException("timeout")).action)
    }

    @Test
    fun respectsRetryAfterAndStopsAfterFiveAttempts() {
        assertEquals(30_000L, retryDelay(1, null, 0))
        assertEquals(240_000L, retryDelay(4, null, 0))
        assertNull(retryDelay(5, null, 0))
        assertEquals(300_000L, retryDelay(1, "300", 0))
        assertEquals(120_000L, retryDelay(1, "Thu, 01 Jan 1970 00:02:00 GMT", 0))
        assertEquals(30_000L, retryDelay(1, "invalid", 0))
    }
}
