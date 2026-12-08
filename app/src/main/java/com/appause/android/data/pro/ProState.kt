package com.appause.android.data.pro

import com.appause.android.BuildConfig

import android.content.Context
import com.appause.android.data.settings.SettingsDataStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException

private const val TRIAL_DURATION_SECONDS = 7L * 24 * 60 * 60

/**
 * Bounded tolerance for server/device clock skew in the "token issued in the
 * future" check. W4 recovered-token evidence does not prove the source of
 * any skew; keep this leeway small and fail closed on larger differences.
 * The lower bound (iat >= activatedAt) and exact response window remain
 * required.
 */
private const val CLOCK_SKEW_LEEWAY_SECONDS = 60L
private const val ENTITLEMENT_REFRESH_MAX_MILLIS = 60_000L

/**
 * Result of a server-side activation attempt ([ProState.redeemCode]).
 * The UI maps [Error.reason] to a user-facing string.
 */
sealed interface RedeemResult {
    data object Success : RedeemResult
    data object TrialStarted : RedeemResult
    data class Error(val reason: String) : RedeemResult
}

enum class ProAccessStatus {
    FREE,
    TRIAL_ACTIVE,
    TRIAL_EXPIRED,
    EXPIRING_ACTIVE,
    LIFETIME,
    DEBUG
}

data class ProEntitlement(
    val status: ProAccessStatus,
    val expiresAt: Long? = null
) {
    val isPro: Boolean
        get() = status == ProAccessStatus.TRIAL_ACTIVE ||
            status == ProAccessStatus.EXPIRING_ACTIVE ||
            status == ProAccessStatus.LIFETIME ||
            status == ProAccessStatus.DEBUG
}

internal fun classifyLicenseClaims(claims: LicenseClaims?, nowSeconds: Long): ProEntitlement {
    if (claims == null) return ProEntitlement(ProAccessStatus.FREE)
    val expiresAt = claims.exp?.times(1000L)
    if (claims.trial) {
        return if (claims.exp != null && nowSeconds < claims.exp) {
            ProEntitlement(ProAccessStatus.TRIAL_ACTIVE, expiresAt)
        } else {
            ProEntitlement(ProAccessStatus.TRIAL_EXPIRED, expiresAt)
        }
    }
    if (claims.exp == null) return ProEntitlement(ProAccessStatus.LIFETIME)
    return if (nowSeconds < claims.exp) {
        ProEntitlement(ProAccessStatus.EXPIRING_ACTIVE, expiresAt)
    } else {
        ProEntitlement(ProAccessStatus.FREE)
    }
}

/**
 * Lifetime codes are normally redeemed only after the 7-day trial, so that trial
 * retention can be measured. One exception: a device with no trial on record
 * whose trial start just FAILED (for example the server was unreachable, or the
 * app was reinstalled and lost its expired trial) may redeem directly. Without
 * it, a user who already holds a code has no way to enter it.
 */
internal fun canRedeemLifetimeCode(status: ProAccessStatus, trialStartFailed: Boolean = false): Boolean =
    status == ProAccessStatus.TRIAL_EXPIRED ||
        (trialStartFailed && status == ProAccessStatus.FREE)

internal fun canStartProTrial(status: ProAccessStatus): Boolean =
    status == ProAccessStatus.FREE

internal fun remainingTrialMillis(expiresAtMillis: Long, nowMillis: Long): Long =
    (expiresAtMillis - nowMillis).coerceAtLeast(0L)

internal fun nonDecreasingClockMillis(previousMillis: Long, currentMillis: Long): Long =
    maxOf(previousMillis, currentMillis)

internal fun entitlementRefreshDelayMillis(
    entitlement: ProEntitlement,
    nowMillis: Long
): Long? {
    when (entitlement.status) {
        ProAccessStatus.TRIAL_ACTIVE,
        ProAccessStatus.EXPIRING_ACTIVE,
        ProAccessStatus.DEBUG -> Unit
        else -> return null
    }

    val expiresAt = entitlement.expiresAt ?: return null
    val remaining = remainingTrialMillis(expiresAt, nowMillis)
    if (remaining == 0L) return 1L
    return minOf(remaining, ENTITLEMENT_REFRESH_MAX_MILLIS)
}

/**
 * A single HTTP response from the redeem endpoint, decoupled from the concrete
 * [HttpURLConnection] so the [ProState.redeemCode] flow can be exercised in
 * tests without a real network. The production implementation
 * ([HttpUrlConnectionTransport]) performs the real POST; tests supply fakes.
 */
data class RedeemHttpResponse(val code: Int, val body: String)

/**
 * Performs the one-time redeem POST and returns the raw HTTP response.
 * Kept as a single-method interface so tests can stub any server behavior
 * (timeouts, status codes, malformed bodies) without touching sockets.
 */
fun interface RedeemTransport {
    fun postRedeem(requestBody: String): RedeemHttpResponse
}

/** Performs the anonymous one-tap trial start POST. */
fun interface TrialTransport {
    fun postTrialStart(requestBody: String): RedeemHttpResponse
}

/**
 * Default [RedeemTransport] backed by [HttpURLConnection]. Behaves exactly like
 * the original inline implementation of [ProState.redeemCode]: POSTs JSON to
 * `{baseUrl}/api/redeem` with 15s connect/read timeouts, and returns the status
 * code plus the response body (success stream or error stream).
 */
class HttpUrlConnectionTransport(private val baseUrl: String) : RedeemTransport, TrialTransport {
    override fun postRedeem(requestBody: String): RedeemHttpResponse {
        return postJson("/api/redeem", requestBody)
    }

    override fun postTrialStart(requestBody: String): RedeemHttpResponse {
        return postJson("/api/trial/start", requestBody)
    }

    private fun postJson(path: String, requestBody: String): RedeemHttpResponse {
        val url = URL("$baseUrl$path")
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Accept", "application/json")
        conn.doOutput = true
        conn.connectTimeout = 15000
        conn.readTimeout = 15000

        try {
            conn.outputStream.use { os ->
                os.write(requestBody.toByteArray(Charsets.UTF_8))
            }

            val code = conn.responseCode
            val body = if (code in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else {
                conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
            }
            return RedeemHttpResponse(code, body)
        } finally {
            conn.disconnect()
        }
    }
}

/**
 * Sends [request] to each candidate in order and returns the first HTTP response.
 *
 * Only network-level failures (IOException: timeout, DNS, TLS, connection reset)
 * move on to the next candidate. Any HTTP response — even an error status — means
 * the server was reached, so it is returned as-is and never retried elsewhere.
 *
 * Retrying on another address is safe because every address reaches the same
 * Worker, which binds by device: a repeated request from this device is treated
 * as the same device again, never as a new one.
 *
 * If every candidate fails, the FIRST failure is rethrown: the primary address is
 * the one users are expected to reach, so its error is the most useful to show.
 */
internal fun <T> firstReachableResponse(
    candidates: List<T>,
    request: (T) -> RedeemHttpResponse
): RedeemHttpResponse {
    var firstFailure: IOException? = null
    for (candidate in candidates) {
        try {
            return request(candidate)
        } catch (e: IOException) {
            if (firstFailure == null) firstFailure = e
        }
    }
    throw firstFailure ?: IOException("No activation server address configured")
}

/** Production transport: tries each activation server address in order. */
class FallbackHttpTransport(baseUrls: List<String>) : RedeemTransport, TrialTransport {
    private val transports = baseUrls.map { HttpUrlConnectionTransport(it) }

    override fun postRedeem(requestBody: String): RedeemHttpResponse =
        firstReachableResponse(transports) { it.postRedeem(requestBody) }

    override fun postTrialStart(requestBody: String): RedeemHttpResponse =
        firstReachableResponse(transports) { it.postTrialStart(requestBody) }
}

/**
 * ProState — the single source of truth for Appause Pro status.
 *
 * Plan B (this file): Pro is unlocked only when a LICENSE TOKEN is present AND
 * verifies locally:
 *   - the token's RS256 signature matches the embedded server public key
 *     ([ServerKeys]),
 *   - it has not expired,
 *   - if it is device-bound, the "device" claim matches this device's
 *     fingerprint ([DeviceKeyStore]).
 *
 * The token is stored in DataStore so Pro survives process death and the
 * verified entitlement can be checked offline after activation.
 *
 * A separate debug flag (debug builds only) can force Pro on for development.
 * The signing private key stays server-side, so a fork of this open-source repo
 * cannot mint valid tokens — it can only verify them.
 *
 * ## Testability
 * The redeem flow is isolated behind small, optional seams so it can be unit
 * tested without a network or the real signing key (which is intentionally
 * absent from the repo):
 *   - [transport] — the HTTP layer (defaults to [HttpUrlConnectionTransport]).
 *   - [fingerprintProvider] — device fingerprint (defaults to [DeviceKeyStore]).
 *   - [tokenVerifier] — JWT verification (defaults to [LicenseVerifier]).
 *   - [tokenPersister] — where a verified token is stored (defaults to
 *     [SettingsDataStore.setLicenseToken]).
 *   - [dispatcher] — coroutine dispatcher for the network call.
 * Every default reproduces the original production behavior, so no caller that
 * uses the `ProState(settings, context)` constructor changes.
 */
class ProState(
    private val settings: SettingsDataStore,
    private val context: Context,
    // ── Test seams (all default to production behavior) ──
    private val transport: RedeemTransport? = null,
    private val trialTransport: TrialTransport? = null,
    private val fingerprintProvider: (() -> String)? = null,
    private val tokenVerifier: ((String, String) -> LicenseClaims?)? = null,
    private val tokenPersister: (suspend (String) -> Unit)? = null,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val currentEntitlement: (suspend () -> ProEntitlement)? = null
) {

    private val lastObservedWallClockMillis = AtomicLong(System.currentTimeMillis())

    /**
     * Last claims the REAL license path successfully verified, with the token
     * they were verified under.
     *
     * Why hold on to them: entitlement resolution reads the Android Keystore
     * on every (re)collection of the entitlement flow, and Keystore can fail
     * TRANSIENTLY (early boot, KeyMint hiccup, after an OTA). Collapsing such
     * a failure to FREE used to make [isPro] lie to every gate — most
     * destructively, GroupEditorViewModel.save() persists a re-remind wipe
     * whenever it observes isPro == false. Holding the last claims verified
     * for the SAME token keeps the entitlement stable across the outage while
     * still failing closed when nothing has ever verified (no claims → FREE)
     * and when the answer is a hard "invalid" (null claims → FREE).
     */
    private data class VerifiedClaims(val token: String, val claims: LicenseClaims)

    @Volatile
    private var lastVerified: VerifiedClaims? = null

    /** Keep a wall-clock rollback from extending an entitlement in this process. */
    private fun wallClockNowMillis(): Long = lastObservedWallClockMillis.updateAndGet { previous ->
        nonDecreasingClockMillis(previous, System.currentTimeMillis())
    }

    private fun effectiveNowMillis(): Long =
        wallClockNowMillis() + BuildConfig.DEBUG_TIME_OFFSET_MILLIS

    private val defaultVerifier: (String, String) -> LicenseClaims? = { token, fp ->
        LicenseVerifier.verify(
            token,
            LicenseVerifier.parsePublicKey(ServerKeys.SERVER_PUBLIC_KEY_PEM),
            fp,
            requireDeviceBinding = ServerKeys.IS_PRODUCTION_KEY
        )
    }

    /**
     * Verifier for the entitlement re-resolution path ([resolveRealEntitlement]).
     * Unlike [defaultVerifier] it skips the verifier's own expiry check: the
     * classification re-evaluates "exp" against the (debug-offset) clock on
     * every resolution, so an expired token must still classify as
     * TRIAL_EXPIRED (which gates redemption) rather than vanish into FREE.
     */
    private val defaultRealVerifier: (String, String) -> LicenseClaims? = { token, fp ->
        LicenseVerifier.verify(
            token,
            LicenseVerifier.parsePublicKey(ServerKeys.SERVER_PUBLIC_KEY_PEM),
            fp,
            requireDeviceBinding = ServerKeys.IS_PRODUCTION_KEY,
            checkExpiry = false
        )
    }
    private val defaultFingerprint: () -> String = {
        DeviceKeyStore.getDeviceFingerprint(context)
    }
    private val defaultPersister: suspend (String) -> Unit = {
        settings.setLicenseToken(it)
    }

    /** Free-tier limits. Paid users are not constrained by these. */
    companion object {
        /** Free users can create at most this many groups. */
        const val FREE_GROUP_LIMIT = 1

        /**
         * Cooldown cap for everyone. Longer cooldown was a Pro perk but is now
         * free for all users, so the free and pro caps are identical.
         */
        const val FREE_COOLDOWN_MAX_SECONDS = 60

        /** Pro users can set cooldowns up to this many seconds. */
        const val PRO_COOLDOWN_MAX_SECONDS = 60

        /**
         * Stats history window for everyone. Longer history was a Pro perk but
         * is now free for all users, so the free and pro windows are identical.
         */
        const val FREE_STATS_DAYS = 365

        /** Pro users see up to this many days of history (effectively all). */
        const val PRO_STATS_DAYS = 365
    }

    /**
     * Whether Appause Pro is currently unlocked.
     * True if the debug flag is on (debug builds) OR a stored license token
     * verifies locally (signature + expiry + device binding).
     */
    /**
     * The entitlement the REAL license path produces, ignoring any debug
     * override. Unchanged from before the override existed, so production
     * behaviour is identical.
     *
     * Transient verification failures (a thrown Keystore/verifier error) hold
     * the last claims verified for this token instead of resolving to FREE —
     * see [lastVerified]. A non-throwing "invalid" answer (null claims) is
     * authoritative and always resolves FREE.
     */
    private fun resolveRealEntitlement(token: String, debugFlag: Boolean): ProEntitlement {
        if (debugFlag) return ProEntitlement(ProAccessStatus.DEBUG)
        if (token.isBlank()) return ProEntitlement(ProAccessStatus.FREE)
        val claims = runCatching {
            val fingerprint = fingerprintProvider?.invoke() ?: defaultFingerprint()
            (tokenVerifier ?: defaultRealVerifier)(token, fingerprint)
        }.fold(
            onSuccess = { claims ->
                // A non-throwing answer — including null ("signature/binding
                // invalid") — is authoritative: only a genuinely verified
                // token may refresh the last-known-good state.
                if (claims != null) lastVerified = VerifiedClaims(token, claims)
                claims
            },
            // Verification THREW (Keystore/KeyMint outage), which says nothing
            // about the token itself. Hold the claims last verified for THIS
            // token instead of collapsing to FREE; nothing ever verified → FREE.
            onFailure = { lastVerified?.takeIf { it.token == token }?.claims }
        )
        return classifyLicenseClaims(claims, effectiveNowMillis() / 1000L)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val entitlement: Flow<ProEntitlement> = combine(
        settings.licenseToken,
        settings.isProDebug,
        DebugActivationStore.overrideFlow(context)
    ) { token, debugFlag, override -> Triple(token, debugFlag, override) }
        .flatMapLatest { (token, debugFlag, override) ->
            flow {
                while (true) {
                    val rawNowMillis = wallClockNowMillis()
                    // Re-resolve signed expiry while a timed entitlement is active. The
                    // final delay is shortened to land on its expiry boundary.
                    val current = DebugActivationPolicy.resolve(
                        override = override,
                        real = resolveRealEntitlement(token, debugFlag),
                        // DebugActivationStore stamps this expiry with raw wall time;
                        // token tests alone use the configured debug time offset.
                        nowMillis = rawNowMillis
                    )
                    emit(current)
                    val clockForEntitlement = if (current.status == ProAccessStatus.DEBUG) {
                        rawNowMillis
                    } else {
                        effectiveNowMillis()
                    }
                    val refreshAfter = entitlementRefreshDelayMillis(current, clockForEntitlement)
                        ?: return@flow
                    delay(refreshAfter)
                }
            }
    }

    val isPro: Flow<Boolean> = entitlement.map { it.isPro }

    /** Debug-only unlock — only ever called from debug builds. */
    suspend fun unlockProDebug() {
        settings.setProUnlocked(true)
    }

    /**
     * Redeem an activation code against the Plan B server (Cloudflare Worker).
     *
     * Flow:
     *  1. Compute this device's fingerprint (Android Keystore public key).
     *  2. POST { code, device } to /api/redeem, trying each address in
     *     [ProConfig.WORKER_BASE_URLS] until one is reachable.
     *  3. On success the server returns a signed, device-bound JWT which we
     *     verify locally ([processRedemptionResponse]) before storing — so a
     *     tampered or forged response never flips Pro on.
     *
     * This is the only network call in the app, and it is one-time (activation).
     * Returns [RedeemResult.Success] only when the returned token verifies.
     *
     * @param trialStartFailed true when this device tried to start its trial on
     *   this screen and that failed. See [canRedeemLifetimeCode].
     */
    suspend fun redeemCode(code: String, trialStartFailed: Boolean = false): RedeemResult {
        val current = currentEntitlement?.invoke() ?: this.entitlement.first()
        if (current.status == ProAccessStatus.TRIAL_ACTIVE) {
            return RedeemResult.Error("trial_not_expired")
        }
        if (current.isPro) return RedeemResult.Error("already_active")
        if (!canRedeemLifetimeCode(current.status, trialStartFailed)) {
            return RedeemResult.Error("trial_not_expired")
        }

        val effectiveTransport = transport ?: run {
            val bases = ProConfig.WORKER_BASE_URLS.filter { it.isNotBlank() }
            if (bases.isEmpty()) return RedeemResult.Error("worker_not_configured")
            FallbackHttpTransport(bases)
        }

        return withContext(dispatcher) {
            val fingerprint = try {
                fingerprintProvider?.invoke() ?: defaultFingerprint()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withContext RedeemResult.Error("device_key_unavailable")
            }
            if (fingerprint.isBlank()) return@withContext RedeemResult.Error("device_key_unavailable")

            val body = JSONObject()
                .put("code", code.trim().uppercase())
                .put("device", fingerprint)
                .toString()
            val response = try {
                effectiveTransport.postRedeem(body)
            } catch (_: SocketTimeoutException) {
                return@withContext RedeemResult.Error("network_timeout")
            } catch (_: UnknownHostException) {
                return@withContext RedeemResult.Error("network_dns_failed")
            } catch (_: SSLException) {
                return@withContext RedeemResult.Error("network_tls_failed")
            } catch (_: MalformedURLException) {
                return@withContext RedeemResult.Error("worker_not_configured")
            } catch (_: ProtocolException) {
                return@withContext RedeemResult.Error("response_invalid")
            } catch (_: IOException) {
                return@withContext RedeemResult.Error("network_connection_failed")
            }
            processRedemptionResponse(response, fingerprint)
        }
    }

    /** Start the one-time seven-day trial without requiring an activation code. */
    suspend fun startTrial(): RedeemResult {
        val current = currentEntitlement?.invoke() ?: this.entitlement.first()
        if (current.isPro) return RedeemResult.Error("already_active")
        if (!canStartProTrial(current.status)) {
            return RedeemResult.Error("trial_expired")
        }

        val effectiveTransport = trialTransport ?: (transport as? TrialTransport) ?: run {
            val bases = ProConfig.WORKER_BASE_URLS.filter { it.isNotBlank() }
            if (bases.isEmpty()) return RedeemResult.Error("worker_not_configured")
            FallbackHttpTransport(bases)
        }

        return withContext(dispatcher) {
            try {
                val fingerprint = fingerprintProvider?.invoke() ?: defaultFingerprint()
                val body = JSONObject().put("device", fingerprint).toString()
                processTrialResponse(effectiveTransport.postTrialStart(body), fingerprint)
            } catch (e: Exception) {
                RedeemResult.Error("network_error")
            }
        }
    }

    private suspend fun processTrialResponse(
        response: RedeemHttpResponse,
        fingerprint: String
    ): RedeemResult {
        if (response.code !in 200..299) {
            val reason = runCatching {
                JSONObject(response.body).optString("error", "http_${response.code}")
            }.getOrDefault("http_${response.code}")
            return RedeemResult.Error(reason)
        }

        val body = JSONObject(response.body)
        val token = body.getString("token")
        val activatedAt = body.optLong("activatedAt", 0L)
        val expiresAt = body.optLong("expiresAt", 0L)
        val verifier = tokenVerifier ?: defaultVerifier
        val claims = verifier(token, fingerprint)
        val nowSeconds = effectiveNowMillis() / 1000L
        val expiryMatchesResponse = claims?.exp != null && claims.exp == expiresAt / 1000L
        val issuedAtIsValid = claims?.iat != null &&
            claims.iat >= activatedAt / 1000L &&
            claims.iat <= nowSeconds + CLOCK_SKEW_LEEWAY_SECONDS
        val hasSevenDayWindow = activatedAt > 0L && expiresAt - activatedAt == TRIAL_DURATION_SECONDS * 1000L
        if (
            claims == null ||
            claims.tier != "pro" ||
            !claims.trial ||
            claims.exp == null ||
            claims.exp <= nowSeconds ||
            !expiryMatchesResponse ||
            !issuedAtIsValid ||
            !hasSevenDayWindow
        ) {
            return RedeemResult.Error("token_verify_failed")
        }
        (tokenPersister ?: defaultPersister).invoke(token)
        return RedeemResult.TrialStarted
    }

    private suspend fun processRedemptionResponse(
        response: RedeemHttpResponse,
        fingerprint: String
    ): RedeemResult {
        if (response.code !in 100..599) return RedeemResult.Error("response_invalid")
        if (response.code !in 200..299) {
            val reason = runCatching {
                JSONObject(response.body).optString("error", "http_${response.code}")
            }.getOrDefault("http_${response.code}")
            val serverCode = when (reason) {
                "invalid_code", "device_limit_reached", "bad_request", "trial_expired",
                "signing_failed" -> reason
                else -> "http_${response.code}"
            }
            return RedeemResult.Error(serverCode)
        }
        val token = try {
            (JSONObject(response.body).opt("token") as? String)?.trim()
        } catch (_: JSONException) {
            return RedeemResult.Error("response_invalid")
        }
        if (token.isNullOrBlank()) return RedeemResult.Error("response_token_missing")

        val verifier = tokenVerifier
        if (verifier != null) {
            if (verifier(token, fingerprint) == null) return RedeemResult.Error("token_verify_failed")
        } else {
            val publicKey = try {
                LicenseVerifier.parsePublicKey(ServerKeys.SERVER_PUBLIC_KEY_PEM)
            } catch (_: GeneralSecurityException) {
                return RedeemResult.Error("license_key_unavailable")
            } catch (_: IllegalArgumentException) {
                return RedeemResult.Error("license_key_unavailable")
            }
            val verification = LicenseVerifier.verifyWithReason(
                token, publicKey, fingerprint, requireDeviceBinding = ServerKeys.IS_PRODUCTION_KEY
            )
            if (verification is LicenseVerification.Rejected) return RedeemResult.Error(verification.reason)
        }

        try {
            (tokenPersister ?: defaultPersister).invoke(token)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return RedeemResult.Error("license_save_failed")
        }
        return RedeemResult.Success
    }

}
