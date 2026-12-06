package com.example.api

import com.example.BuildConfig
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.io.IOException
import java.util.concurrent.TimeUnit

object HomeAssistantClient {
    private val moshi = Moshi.Builder()
        .add(KotlinJsonAdapterFactory())
        .build()

    fun formatBaseUrl(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return "https://localhost/"
        return if (trimmed.endsWith("/")) trimmed else "$trimmed/"
    }

    /**
     * HTTP logging that cannot leak the long-lived token.
     *
     * This was `Level.BODY`, unconditionally — not gated on `BuildConfig.DEBUG` — while
     * [createService] adds `Authorization: Bearer <token>` to every request. The shipped builds
     * are debuggable, so `adb logcat` carried the Home Assistant token in clear text, which
     * quietly undid the masking added to the settings screen.
     *
     * It was also drowning the log: roughly 11,800 okhttp lines filled the entire main buffer in
     * under six minutes on both tablets, so nothing else survived long enough to be read when
     * something actually went wrong.
     */
    private fun buildLoggingInterceptor(): HttpLoggingInterceptor =
        HttpLoggingInterceptor().apply {
            level = if (com.example.BuildConfig.DEBUG) {
                HttpLoggingInterceptor.Level.BASIC
            } else {
                HttpLoggingInterceptor.Level.NONE
            }
            redactHeader("Authorization")
        }

    /**
     * One OkHttpClient for the whole app, built once.
     *
     * Every call to [createService] used to build its own, and each OkHttpClient brings a
     * ConnectionPool and a Dispatcher with its own thread pool. Sharing one client also means
     * sockets are actually reused between the state poll, the history fetches and the service.
     *
     * The token is read from [HaSession] for every request (2026-12-06). This client used to keep
     * one global token, set by whichever caller had last called [initialize], and to send a
     * request with no Authorization header at all when it had none. Home Assistant counts both a
     * refused token and a missing one as a failed login, and bans the address after five.
     */
    private val sharedClient: OkHttpClient by lazy {
        val authInterceptor = Interceptor { chain -> authorize(chain) }

        OkHttpClient.Builder()
            .addInterceptor(authInterceptor)
            .addInterceptor(buildLoggingInterceptor())
            .connectTimeout(30, TimeUnit.SECONDS)
            // The 30-day history queries are far slower to arrive than a state read. This used to
            // be 30s for everything, so a slow history response was cancelled part-way and then
            // retried, doubling the work at exactly the wrong moment.
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            // Re-sends only when a connection fails before an answer, never on a 401 or 403 (no
            // Authenticator is set), so it cannot turn one refusal into several.
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * Every REST request to Home Assistant goes through here:
     * - The home address is plain HTTP and only for the home Wi-Fi (see HomeNetwork). A request
     *   for it anywhere else stops here, before the token is attached.
     * - Once Home Assistant has refused this device's token, nothing is sent until a new sign-in.
     * - No token, no request: one without an Authorization header is a failed login too.
     * - A 401 or 403 stops everything (HaSession.reportRefused) and is never retried.
     */
    private fun authorize(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!HomeNetwork.mayUse(request.url.toString())) {
            throw IOException("The home address is only used on the home Wi-Fi")
        }
        if (HaSession.isRefused()) {
            throw HaAuthRefusedException("Home Assistant refused this device's token. Sign in again.")
        }
        var token = HaSession.currentToken()
        if (token.isEmpty()) {
            throw HaNotSignedInException("Not signed in to Home Assistant")
        }
        // Until Home Assistant has accepted this token once, one request at a time: the others
        // wait here for its answer, and stop if it was a refusal.
        var holdingProbe = false
        if (!HaSession.isConfirmed(token)) {
            if (!HaSession.acquireProbe(PROBE_WAIT_MS)) {
                throw IOException("Still waiting for Home Assistant to answer the first request")
            }
            holdingProbe = true
            token = HaSession.currentToken()
            if (HaSession.isRefused() || token.isEmpty()) {
                HaSession.releaseProbe()
                if (HaSession.isRefused()) {
                    throw HaAuthRefusedException("Home Assistant refused this device's token. Sign in again.")
                }
                throw HaNotSignedInException("Not signed in to Home Assistant")
            }
            if (HaSession.isConfirmed(token)) {
                HaSession.releaseProbe()
                holdingProbe = false
            }
        }
        try {
            val response = chain.proceed(
                request.newBuilder()
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer $token")
                    .build()
            )
            if (response.code == 401 || response.code == 403) {
                val code = response.code
                response.close()
                HaSession.reportRefused(code, "${request.method} ${request.url.encodedPath}", "rest", token)
                throw HaAuthRefusedException("Home Assistant refused this device's token ($code). Sign in again.")
            }
            // Anything below 500 got past Home Assistant's token check.
            if (response.code < 500) HaSession.confirm(token)
            return response
        } finally {
            if (holdingProbe) HaSession.releaseProbe()
        }
    }

    private const val PROBE_WAIT_MS = 30_000L

    fun createService(baseUrl: String): HomeAssistantApi {
        val formattedUrl = formatBaseUrl(baseUrl)

        // Retrofit instances are cheap; the client they share is not. Only the base URL differs
        // between primary and backup, so this is all that needs rebuilding on failover.
        return Retrofit.Builder()
            .baseUrl(formattedUrl)
            .client(sharedClient)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
            .create(HomeAssistantApi::class.java)
    }

    /**
     * Unauthenticated client for the login flow. Shares the connection pool and thread pool of
     * [sharedClient] rather than standing up a second one, but drops the auth header — logging in
     * is precisely when there is no token to send.
     */
    private val authFlowClient: OkHttpClient by lazy {
        sharedClient.newBuilder()
            .also { it.interceptors().clear() }
            .addInterceptor(buildLoggingInterceptor())
            .build()
    }

    fun createAuthService(baseUrl: String): HomeAssistantApi {
        val formattedUrl = formatBaseUrl(baseUrl)

        return Retrofit.Builder()
            .baseUrl(formattedUrl)
            .client(authFlowClient)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
            .create(HomeAssistantApi::class.java)
    }

    /**
     * One read of the states with a token that has not been stored yet: the paste-a-token sign-in.
     * Sent once, outside the shared client, so a wrong token is one failed attempt and does not
     * stop the app (there is nothing running to stop). A 401 comes back as a retrofit2.HttpException.
     */
    suspend fun probeStates(baseUrl: String, token: String): List<EntityState> {
        if (!HomeNetwork.mayUse(baseUrl)) throw IOException("The home address is only used on the home Wi-Fi")
        val probeClient = authFlowClient.newBuilder()
            .retryOnConnectionFailure(false)
            .addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("Authorization", "Bearer ${token.trim()}").build())
            }
            .build()
        return Retrofit.Builder()
            .baseUrl(formatBaseUrl(baseUrl))
            .client(probeClient)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
            .create(HomeAssistantApi::class.java)
            .getStates()
    }

    @Volatile
    private var activeService: HomeAssistantApi? = null

    /** Points REST requests at [url]. The token always comes from HaSession. */
    fun initialize(url: String) {
        activeService = createService(url)
    }

    val service: HomeAssistantApi
        get() {
            var s = activeService
            if (s == null) {
                synchronized(this) {
                    s = activeService
                    if (s == null) {
                        val buildUrl = try {
                            BuildConfig.HA_URL
                        } catch (e: Exception) {
                            ""
                        }
                        // Nothing has initialized the client yet: the main address, by the same
                        // rule as everywhere else, rather than the build's placeholder.
                        s = createService(resolveMainHaUrl(buildUrl, null))
                        activeService = s
                    }
                }
            }
            return s!!
        }
}
