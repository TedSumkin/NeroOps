package ru.neroops.data.remote

import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okhttp3.ResponseBody
import okio.BufferedSink
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.*

interface DiaryApi {
    @GET("health") suspend fun health(): Response<Health>

    @GET("bootstrap") suspend fun bootstrap(): Response<Bootstrap>

    @GET("entries")
    suspend fun page(
        @Query("limit") limit: Int = 200,
        @Query("offset") offset: Int = 0,
    ): Response<Page>

    @GET("entries/ids") suspend fun ids(): Response<List<String>>

    @GET("entries/{id}") suspend fun entry(@Path("id") id: String): Response<Entry>

    @POST("entries") suspend fun create(@Body fields: EntryCreate): Response<Entry>

    @PATCH("entries/{id}")
    suspend fun edit(
        @Path("id") id: String,
        @Header("If-Match") etag: String,
        @Body fields: EntryChanges,
    ): Response<Entry>

    @PATCH("pet")
    suspend fun editPet(
        @Header("If-Match") etag: String,
        @Body fields: PetChanges,
    ): Response<Pet>

    @DELETE("entries/{id}")
    suspend fun remove(
        @Path("id") id: String,
        @Header("If-Match") etag: String,
    ): Response<Unit>

    @Multipart
    @POST("entries/{id}/attachments")
    suspend fun upload(
        @Path("id") id: String,
        @Header("If-Match") etag: String,
        @Header("X-Attachment-ID") attachment: String,
        @Part file: MultipartBody.Part,
    ): Response<Attachment>

    @Streaming
    @GET("attachments/{id}")
    suspend fun file(@Path("id") id: String): Response<ResponseBody>

    @DELETE("attachments/{id}")
    suspend fun removeFile(
        @Path("id") id: String,
        @Header("If-Match") etag: String,
    ): Response<Unit>

    @GET("reports/summary")
    suspend fun summary(
        @Query("from") from: String,
        @Query("to") to: String,
    ): Response<Summary>

    @GET("reports/health")
    suspend fun report(
        @Query("from") from: String,
        @Query("to") to: String,
    ): Response<Report>

    @GET("exercises") suspend fun exercises(): Response<List<Exercise>>

    @POST("exercises") suspend fun addExercise(@Body draft: ExerciseDraft): Response<Exercise>

    @PUT("exercises/{id}")
    suspend fun updateExercise(
        @Path("id") id: String,
        @Header("If-Match") etag: String,
        @Body draft: ExerciseDraft,
    ): Response<Exercise>

    @DELETE("exercises/{id}")
    suspend fun removeExercise(
        @Path("id") id: String,
        @Header("If-Match") etag: String,
    ): Response<Unit>

    @Streaming @GET("export?include_exercises=true") suspend fun export(): Response<ResponseBody>
}

fun origin(text: String): String {
    val value = text.trim()
    val uri = URI.create(value)
    require(uri.scheme.equals("https", true) && uri.rawAuthority != null)
    require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
    require(uri.rawPath in listOf("", "/") && !uri.rawAuthority.endsWith(":"))
    val url = value.toHttpUrl()
    require(uri.host != null && url.isHttps)
    if (url.host.matches(Regex("[0-9.]+"))) {
        val parts = url.host.split('.')
        require(
            parts.size == 4 &&
                parts.all { it.toIntOrNull() in 0..255 && it.toInt().toString() == it }
        )
    }
    return url.toString().removeSuffix("/")
}

fun profileKey(address: String, login: String, pet: String): String {
    require(login.isNotBlank() && ':' !in login && login.none { it.isISOControl() })
    val identity = wire.encodeToString(listOf(origin(address), login, requireUuid(pet)))
    return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).hex()
}

fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

// The proxy limits all clients behind one IP to 5 requests/second. Share the
// budget between foreground reads, reports and the worker, including retries.
private object RequestPace {
    private var next = 0L

    @Synchronized
    fun awaitTurn() {
        val now = System.nanoTime()
        val wait = next - now
        if (wait > 0) {
            try {
                TimeUnit.NANOSECONDS.sleep(wait)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Interrupted")
            }
        }
        next = System.nanoTime() + 240_000_000L
    }
}

private val defaults by lazy {
    OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.MINUTES)
        .build()
}

fun service(
    address: String,
    login: String,
    password: String,
    http: OkHttpClient = defaults,
): DiaryApi = service(address, login, password, http, bearer = false)

fun service(
    address: String,
    login: String,
    password: String,
    http: OkHttpClient = defaults,
    bearer: Boolean,
    onUnauthorized: (() -> Unit)? = null,
): DiaryApi {
    require(login.isNotBlank() && ':' !in login && login.none { it.isISOControl() })
    require(password.isNotEmpty())
    val authorization =
        if (bearer) "Bearer $password" else Credentials.basic(login, password, Charsets.UTF_8)
    return transport(address, http, authorization, if (bearer) onUnauthorized else null)
        .create(AuthenticatedDiary::class.java)
}

private interface AuthenticatedDiary : DiaryApi, AccountActions

interface AccountActions {
    @POST("auth/{action}")
    suspend fun account(
        @Path("action") action: String,
        @Body fields: Map<String, String>,
    ): Response<Unit>
}

suspend fun DiaryApi.account(action: String, fields: Map<String, String>) =
    (this as AccountActions).account(action, fields)

interface AccountApi {
    @POST("auth/{action}")
    suspend fun email(
        @Path("action") action: String,
        @Body fields: Map<String, String>,
    ): Response<Unit>

    @POST("auth/login") suspend fun login(@Body fields: Map<String, String>): Response<EmailSession>
}

@kotlinx.serialization.Serializable
class EmailSession(val email: String, val token: String, val expires: Long)

fun accountService(address: String, http: OkHttpClient = defaults): AccountApi =
    transport(address, http, null).create(AccountApi::class.java)

private fun transport(
    address: String,
    http: OkHttpClient,
    authorization: String?,
    onUnauthorized: (() -> Unit)? = null,
): Retrofit {
    val root = (origin(address) + "/api/v1/").toHttpUrl()
    val client =
        http
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .addInterceptor { chain ->
                val request = chain.request()
                val url = request.url
                if (
                    !url.isHttps ||
                        url.host != root.host ||
                        url.port != root.port ||
                        !url.encodedPath.startsWith(root.encodedPath)
                ) {
                    throw IOException("Unexpected destination")
                }
                RequestPace.awaitTurn()
                val authorized =
                    request
                        .newBuilder()
                        .header("X-NeroOps-Client", "android")
                        .apply { if (authorization != null) header("Authorization", authorization) }
                        .header("Accept", "application/json")
                // Keep application-level replay checks in control of all writes.
                request.body?.let { original ->
                    authorized.method(
                        request.method,
                        object : RequestBody() {
                            override fun isOneShot() = true

                            override fun contentType() = original.contentType()

                            override fun contentLength() = original.contentLength()

                            override fun writeTo(sink: BufferedSink) = original.writeTo(sink)
                        },
                    )
                }
                chain.proceed(authorized.build()).also { response ->
                    if (response.code == 401) onUnauthorized?.invoke()
                }
            }
            .build()
    return Retrofit.Builder()
        .baseUrl(root)
        .client(client)
        .addConverterFactory(wire.asConverterFactory("application/json".toMediaType()))
        .build()
}
