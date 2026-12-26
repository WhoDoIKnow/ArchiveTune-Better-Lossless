/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.modules

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The Cloudflare Turnstile playback session used by Monochrome's unified API.
 *
 * A session lasts for hours and is persisted across restarts. When it is missing or close to
 * expiry, the ChallengeHost composable loads Monochrome's challenge page in a WebView and passes
 * the token back here. The provider JS bridge calls [tokenForMode] so playback waits for a fresh
 * token without blocking the UI thread.
 */
@Singleton
class MonochromePlaybackSession
    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) {
        enum class Challenge { NONE, RUNNING, INTERACTIVE, FAILED }

        private val appContext = context.applicationContext
        private val preferences =
            appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val mutex = Mutex()

        @Volatile
        private var sessionToken: String = preferences.getString(KEY_SESSION, "").orEmpty()

        @Volatile
        private var expiresAtSec: Long = preferences.getLong(KEY_EXPIRES, 0L)

        @Volatile
        private var lastFailureMs: Long = 0L

        @Volatile
        private var pendingToken: CompletableDeferred<String?>? = null

        private val _challenge = MutableStateFlow(Challenge.NONE)
        val challenge: StateFlow<Challenge> = _challenge.asStateFlow()

        init {
            ModuleHostServices.monochromeSessionProvider = { mode ->
                try {
                    tokenForMode(mode)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Timber.tag(TAG).w(error, "Monochrome session request failed")
                    ""
                }
            }
        }

        val current: String
            get() = if (isFresh()) sessionToken else ""

        fun isFresh(): Boolean = expiresAtSec - RENEW_MARGIN_SEC > nowSeconds()

        fun onChallengeState(interactive: Boolean) {
            if (pendingToken == null) return
            val next = if (interactive) Challenge.INTERACTIVE else Challenge.RUNNING
            if (_challenge.value != next) _challenge.value = next
        }

        fun onToken(token: String) {
            val pending = pendingToken
            if (pending != null && !pending.isCompleted) pending.complete(token)
        }

        fun onChallengeError() {
            val pending = pendingToken
            if (pending != null && !pending.isCompleted) pending.complete(null)
        }

        fun dismissFailure() {
            if (_challenge.value == Challenge.FAILED) _challenge.value = Challenge.NONE
        }

        fun retry() {
            lastFailureMs = 0L
            _challenge.value = Challenge.NONE
            scope.launch {
                runCatching { ensure() }
                    .onFailure { if (it is CancellationException) throw it else Timber.tag(TAG).w(it, "Monochrome retry failed") }
            }
        }

        fun invalidate() {
            sessionToken = ""
            expiresAtSec = 0L
            preferences.edit().remove(KEY_SESSION).remove(KEY_EXPIRES).apply()
        }

        suspend fun tokenForMode(mode: String): String =
            when (mode) {
                "0" -> {
                    if (!isFresh()) launchEnsure()
                    current
                }
                "1" -> ensure()
                "2" -> {
                    mutex.withLock {
                        invalidate()
                        lastFailureMs = 0L
                        _challenge.value = Challenge.NONE
                    }
                    ensure()
                }
                else -> ensure()
            }

        private fun launchEnsure() {
            if (pendingToken != null) return
            if (System.currentTimeMillis() - lastFailureMs < FAILURE_COOLDOWN_MS) return
            scope.launch {
                runCatching { ensure() }
                    .onFailure { if (it is CancellationException) throw it else Timber.tag(TAG).w(it, "Monochrome warm-up failed") }
            }
        }

        private suspend fun ensure(): String =
            mutex.withLock {
                if (isFresh()) return@withLock sessionToken
                if (System.currentTimeMillis() - lastFailureMs < FAILURE_COOLDOWN_MS) return@withLock sessionToken
                val pending = CompletableDeferred<String?>()
                pendingToken = pending
                _challenge.value = Challenge.RUNNING
                val token =
                    try {
                        withTimeoutOrNull(CHALLENGE_TIMEOUT_MS) { pending.await() }
                    } catch (error: CancellationException) {
                        if (_challenge.value != Challenge.FAILED) _challenge.value = Challenge.NONE
                        throw error
                    } finally {
                        if (pendingToken === pending) pendingToken = null
                    }
                if (token.isNullOrBlank()) {
                    lastFailureMs = System.currentTimeMillis()
                    _challenge.value = Challenge.FAILED
                    return@withLock sessionToken
                }
                val exchanged = exchange(token)
                if (exchanged) {
                    _challenge.value = Challenge.NONE
                } else {
                    lastFailureMs = System.currentTimeMillis()
                    _challenge.value = Challenge.FAILED
                }
                sessionToken
            }

        private suspend fun exchange(token: String): Boolean =
            withContext(Dispatchers.IO) {
                var failure: Exception? = null
                for (host in SESSION_HOSTS) {
                    val connection =
                        try {
                            (URL("$host/session").openConnection() as HttpURLConnection).apply {
                                requestMethod = "POST"
                                connectTimeout = NETWORK_TIMEOUT_MS
                                readTimeout = NETWORK_TIMEOUT_MS
                                doOutput = true
                                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                                setRequestProperty("Accept", "application/json")
                                setRequestProperty("Origin", ORIGIN)
                                setRequestProperty("Referer", ORIGIN)
                                setRequestProperty("User-Agent", USER_AGENT)
                            }
                        } catch (error: Exception) {
                            failure = error
                            continue
                        }
                    try {
                        val body = JSONObject().put("token", token).toString().toByteArray(Charsets.UTF_8)
                        connection.outputStream.use { it.write(body) }
                        val status = connection.responseCode
                        val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                        if (status !in 200..299) {
                            failure = IOException("Monochrome session request failed with HTTP $status")
                            continue
                        }
                        val json = JSONObject(text)
                        val session = json.optString("session")
                        val expires = json.optLong("expires", 0L).takeIf { it > 0L } ?: (nowSeconds() + RENEW_MARGIN_SEC + 600)
                        synchronized(this@MonochromePlaybackSession) {
                            sessionToken = session
                            expiresAtSec = expires
                        }
                        preferences.edit()
                            .putString(KEY_SESSION, session)
                            .putLong(KEY_EXPIRES, expires)
                            .apply()
                        return@withContext true
                    } catch (error: Exception) {
                        failure = error
                    } finally {
                        runCatching { connection.disconnect() }
                    }
                }
                Timber.tag(TAG).w(failure, "Monochrome session exchange failed")
                false
            }

        private fun nowSeconds(): Long = System.currentTimeMillis() / 1000L

        companion object {
            const val CHALLENGE_URL = "https://monochrome.st/challenge"
            private const val TAG = "MonochromeSession"
            private const val ORIGIN = "https://monochrome.st"
            private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36"
            private const val RENEW_MARGIN_SEC = 30 * 60L
            private const val FAILURE_COOLDOWN_MS = 15_000L
            private const val CHALLENGE_TIMEOUT_MS = 90_000L
            private const val NETWORK_TIMEOUT_MS = 15_000
            private const val PREFERENCES_NAME = "monochrome_playback_session"
            private const val KEY_SESSION = "session"
            private const val KEY_EXPIRES = "expires"
            private val SESSION_HOSTS = listOf("https://api.jukebox.work", "https://apiv2.monochrome.st")
        }
    }
