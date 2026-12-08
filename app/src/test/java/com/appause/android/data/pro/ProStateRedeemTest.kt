package com.appause.android.data.pro

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.appause.android.data.settings.SettingsDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/**
 * Unit tests for [ProState.redeemCode] — the only network call in the app and
 * the money path (one-time Pro activation). The HTTP layer, device fingerprint,
 * token verifier and token persister are all injected (see ProState's test
 * seams), so every server behavior can be simulated without a real network or
 * the real (secret) signing key.
 *
 * These cover the "external requests" failure surface: timeout, non-2xx
 * statuses, empty/malformed JSON, missing fields, device-fingerprint mismatch,
 * and token write success/failure.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProStateRedeemTest {

    private lateinit var context: Application
    private lateinit var settings: SettingsDataStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        settings = SettingsDataStore(context)
    }

    /**
     * Deterministic [RedeemTransport] that records the request body and either
     * returns a canned response or throws (to simulate timeouts / socket errors).
     */
    private class FakeTransport(
        private val response: RedeemHttpResponse? = null,
        private val throwable: Throwable? = null,
        val capturedBodies: MutableList<String> = mutableListOf(),
        val capturedTrialBodies: MutableList<String> = mutableListOf(),
        private val trialResponse: RedeemHttpResponse? = null
    ) : RedeemTransport, TrialTransport {
        override fun postRedeem(requestBody: String): RedeemHttpResponse {
            capturedBodies.add(requestBody)
            throwable?.let { throw it }
            return response ?: RedeemHttpResponse(200, "{}")
        }

        override fun postTrialStart(requestBody: String): RedeemHttpResponse {
            capturedTrialBodies.add(requestBody)
            throwable?.let { throw it }
            return trialResponse ?: response ?: RedeemHttpResponse(200, "{}")
        }
    }

    private fun proState(
        transport: RedeemTransport,
        fingerprint: String = "device-fp-123",
        verifier: ((String, String) -> LicenseClaims?)? = null,
        persister: (suspend (String) -> Unit)? = null,
        entitlement: suspend () -> ProEntitlement = {
            ProEntitlement(ProAccessStatus.TRIAL_EXPIRED)
        }
    ): ProState = ProState(
        settings = settings,
        context = context,
        transport = transport,
        fingerprintProvider = { fingerprint },
        tokenVerifier = verifier,
        tokenPersister = persister,
        dispatcher = Dispatchers.Unconfined,
        currentEntitlement = entitlement
    )

    /** A verifier that accepts any token and reports the given device. */
    private fun acceptingVerifier(device: String = "device-fp-123") =
        { _: String, _: String -> LicenseClaims("pro", device, null, null, null) }

    @Test
    fun `timeout maps to network_timeout`() = runTest {
        val transport = FakeTransport(throwable = SocketTimeoutException("timed out"))
        val result = proState(transport).redeemCode("ABC-123")
        assertTrue(result is RedeemResult.Error)
        assertEquals("network_timeout", (result as RedeemResult.Error).reason)
    }

    @Test
    fun `generic transport IOException maps to connection failure`() = runTest {
        val transport = FakeTransport(throwable = IOException("connection reset"))
        val result = proState(transport).redeemCode("ABC-123")
        assertEquals(RedeemResult.Error("network_connection_failed"), result)
    }

    @Test
    fun `DNS and TLS failures have distinct reasons`() = runTest {
        val dns = proState(FakeTransport(throwable = UnknownHostException())).redeemCode("ABC-123")
        val tls = proState(FakeTransport(throwable = SSLHandshakeException("handshake failed")))
            .redeemCode("ABC-123")
        assertEquals(RedeemResult.Error("network_dns_failed"), dns)
        assertEquals(RedeemResult.Error("network_tls_failed"), tls)
    }

    @Test
    fun `missing device fingerprint stops redemption before the request`() = runTest {
        val transport = FakeTransport()
        val result = proState(transport, fingerprint = "").redeemCode("ABC-123")
        assertEquals(RedeemResult.Error("device_key_unavailable"), result)
        assertTrue(transport.capturedBodies.isEmpty())
    }

    @Test
    fun `non-2xx with server error reason surfaces that reason`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(400, """{"error":"invalid_code"}"""))
        val result = proState(transport).redeemCode("ABC-123")
        assertEquals(RedeemResult.Error("invalid_code"), result)
    }

    @Test
    fun `non-2xx 500 with empty body falls back to http_500`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(500, ""))
        val result = proState(transport).redeemCode("ABC-123")
        assertEquals(RedeemResult.Error("http_500"), result)
    }

    @Test
    fun `non-2xx with malformed error body falls back to http_code`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(404, "{not valid json"))
        val result = proState(transport).redeemCode("ABC-123")
        assertEquals(RedeemResult.Error("http_404"), result)
    }

    @Test
    fun `unrecognized server error uses HTTP status instead of server text`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(503, """{"error":"license_save_failed"}"""))
        assertEquals(RedeemResult.Error("http_503"), proState(transport).redeemCode("ABC-123"))
    }

    @Test
    fun `success 200 with valid token returns Success and writes the token`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(200, """{"token":"GOOD-TOKEN"}"""))
        var written: String? = null
        val result = proState(
            transport,
            verifier = acceptingVerifier(),
            persister = { written = it }
        ).redeemCode("ABC-123")
        assertEquals(RedeemResult.Success, result)
        assertEquals("GOOD-TOKEN", written)
    }

    @Test
    fun `active trial rejects redeem without request or token overwrite`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(200, ""))
        var stored = "TRIAL-TOKEN"
        val result = proState(
            transport,
            persister = { stored = it },
            entitlement = { ProEntitlement(ProAccessStatus.TRIAL_ACTIVE, 1_000_000L) }
        ).redeemCode("NEW-TRIAL")

        assertEquals(RedeemResult.Error("trial_not_expired"), result)
        assertTrue(transport.capturedBodies.isEmpty())
        assertEquals("TRIAL-TOKEN", stored)
    }

    @Test
    fun `free device cannot redeem a lifetime code before the trial expires`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(200, ""))
        val result = proState(
            transport,
            entitlement = { ProEntitlement(ProAccessStatus.FREE) }
        ).redeemCode("ADMIN-CODE")

        assertEquals(RedeemResult.Error("trial_not_expired"), result)
        assertTrue(transport.capturedBodies.isEmpty())
    }

    @Test
    fun `free device can redeem after its trial start failed`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(200, """{"token":"NEW-TOKEN"}"""))
        var stored: String? = null
        val result = proState(
            transport,
            verifier = acceptingVerifier(),
            persister = { stored = it },
            entitlement = { ProEntitlement(ProAccessStatus.FREE) }
        ).redeemCode("LIFETIME-CODE", trialStartFailed = true)

        assertEquals(RedeemResult.Success, result)
        assertEquals("NEW-TOKEN", stored)
    }

    @Test
    fun `failed trial start does not let an active trial redeem`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(200, ""))
        val result = proState(
            transport,
            entitlement = { ProEntitlement(ProAccessStatus.TRIAL_ACTIVE, 1_000_000L) }
        ).redeemCode("ADMIN-CODE", trialStartFailed = true)

        assertEquals(RedeemResult.Error("trial_not_expired"), result)
        assertTrue(transport.capturedBodies.isEmpty())
    }

    @Test
    fun `active trial cannot redeem a lifetime code before expiry`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(200, ""))
        val result = proState(
            transport,
            entitlement = { ProEntitlement(ProAccessStatus.TRIAL_ACTIVE, 1_000_000L) }
        ).redeemCode("ADMIN-CODE")

        assertEquals(RedeemResult.Error("trial_not_expired"), result)
        assertTrue(transport.capturedBodies.isEmpty())
    }

    @Test
    fun `lifetime entitlement rejects redeem without request or token overwrite`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(200, ""))
        var stored = "LIFETIME-TOKEN"
        val result = proState(
            transport,
            persister = { stored = it },
            entitlement = { ProEntitlement(ProAccessStatus.LIFETIME) }
        ).redeemCode("ANOTHER-CODE")

        assertEquals(RedeemResult.Error("already_active"), result)
        assertTrue(transport.capturedBodies.isEmpty())
        assertEquals("LIFETIME-TOKEN", stored)
    }

    @Test
    fun `expired trial remains eligible to redeem`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(200, "{\"token\":\"NEW-TOKEN\"}"))
        var stored: String? = null
        val result = proState(
            transport,
            verifier = acceptingVerifier(),
            persister = { stored = it },
            entitlement = { ProEntitlement(ProAccessStatus.TRIAL_EXPIRED, 1_000_000L) }
        ).redeemCode("RENEW-CODE")

        assertEquals(RedeemResult.Success, result)
        assertTrue(transport.capturedBodies.isNotEmpty())
        assertEquals("NEW-TOKEN", stored)
    }

    @Test
    fun `success 200 but empty body maps to invalid response`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(200, ""))
        val result = proState(transport, verifier = acceptingVerifier()).redeemCode("ABC-123")
        assertEquals(RedeemResult.Error("response_invalid"), result)
    }

    @Test
    fun `success 200 with malformed JSON maps to invalid response`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(200, "totally not json"))
        val result = proState(transport, verifier = acceptingVerifier()).redeemCode("ABC-123")
        assertEquals(RedeemResult.Error("response_invalid"), result)
    }

    @Test
    fun `success 200 with valid JSON missing token field maps to missing license data`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(200, """{"foo":"bar"}"""))
        val result = proState(transport, verifier = acceptingVerifier()).redeemCode("ABC-123")
        assertEquals(RedeemResult.Error("response_token_missing"), result)
    }

    @Test
    fun `token that fails verification maps to token_verify_failed and is not written`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(200, """{"token":"FORGED"}"""))
        var written: String? = null
        val result = proState(
            transport,
            verifier = { _: String, _: String -> null }, // rejects everything
            persister = { written = it }
        ).redeemCode("ABC-123")
        assertEquals(RedeemResult.Error("token_verify_failed"), result)
        assertEquals(null, written)
    }

    @Test
    fun `device-bound token for another device maps to token_verify_failed`() = runTest {
        // Server returns a token bound to a different device; the verifier (which
        // stands in for the real RS256 device-binding check) rejects it.
        val transport = FakeTransport(RedeemHttpResponse(200, """{"token":"JWT-device-OTHER"}"""))
        val verifier = { token: String, _: String ->
            if (token.contains("OTHER")) null else LicenseClaims("pro", "device-fp-123", null, null, null)
        }
        val result = proState(transport, verifier = verifier).redeemCode("ABC-123")
        assertEquals(RedeemResult.Error("token_verify_failed"), result)
    }

    @Test
    fun `token write failure returns local storage error`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(200, """{"token":"GOOD-TOKEN"}"""))
        val result = proState(
            transport,
            verifier = acceptingVerifier(),
            persister = { throw IOException("disk full") }
        ).redeemCode("ABC-123")
        assertEquals(RedeemResult.Error("license_save_failed"), result)
    }

    @Test
    fun `activation code is uppercased before being sent`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(200, """{"token":"GOOD"}"""))
        proState(transport, verifier = acceptingVerifier(), persister = {}).redeemCode("abc-123")
        val sent = transport.capturedBodies.last()
        assertTrue("request body should contain uppercased code", sent.contains("\"code\":\"ABC-123\""))
    }

    @Test
    fun `device fingerprint is included in the request body`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(200, """{"token":"GOOD"}"""))
        proState(transport, fingerprint = "device-fp-xyz", verifier = acceptingVerifier(), persister = {})
            .redeemCode("ABC-123")
        val sent = transport.capturedBodies.last()
        assertTrue(sent.contains("\"device\":\"device-fp-xyz\""))
    }

    @Test
    fun `one-tap trial requires a seven-day trial token before persisting`() = runTest {
        val now = System.currentTimeMillis()
        val transport = FakeTransport(
            trialResponse = RedeemHttpResponse(
                200,
                """{"token":"TRIAL-TOKEN","activatedAt":$now,"expiresAt":${now + 7 * 24 * 60 * 60 * 1000L}}"""
            )
        )
        var stored: String? = null
        val result = proState(
            transport,
            verifier = { _, _ -> LicenseClaims("pro", "device-fp-123", (now / 1000L) + 7 * 24 * 60 * 60, now / 1000L, "trial", true) },
            persister = { stored = it },
            entitlement = { ProEntitlement(ProAccessStatus.FREE) }
        ).startTrial()

        assertEquals(RedeemResult.TrialStarted, result)
        assertEquals("TRIAL-TOKEN", stored)
        assertTrue(transport.capturedTrialBodies.single().contains("\"device\":\"device-fp-123\""))
    }

    @Test
    fun `one-tap trial accepts an idempotent repeat token with newer issued-at`() = runTest {
        val nowSeconds = System.currentTimeMillis() / 1000L
        val activatedAt = (nowSeconds - 60L) * 1000L
        val expiresAt = activatedAt + 7L * 24 * 60 * 60 * 1000L
        val transport = FakeTransport(
            trialResponse = RedeemHttpResponse(
                200,
                """{"token":"REPEAT-TOKEN","activatedAt":$activatedAt,"expiresAt":$expiresAt}"""
            )
        )
        var stored: String? = null
        val result = proState(
            transport,
            verifier = { _, _ -> LicenseClaims("pro", "device-fp-123", expiresAt / 1000L, nowSeconds, "trial", true) },
            persister = { stored = it },
            entitlement = { ProEntitlement(ProAccessStatus.FREE) }
        ).startTrial()

        assertEquals(RedeemResult.TrialStarted, result)
        assertEquals("REPEAT-TOKEN", stored)
    }

    @Test
    fun `one-tap trial rejects a token issued in the future`() = runTest {
        val nowSeconds = System.currentTimeMillis() / 1000L
        val activatedAt = (nowSeconds - 60L) * 1000L
        val expiresAt = activatedAt + 7L * 24 * 60 * 60 * 1000L
        val transport = FakeTransport(
            trialResponse = RedeemHttpResponse(
                200,
                """{"token":"FUTURE-IAT","activatedAt":$activatedAt,"expiresAt":$expiresAt}"""
            )
        )
        var stored: String? = null
        val result = proState(
            transport,
            // 1 hour ahead: far beyond the 60 s clock-skew leeway
            verifier = { _, _ -> LicenseClaims("pro", "device-fp-123", expiresAt / 1000L, nowSeconds + 3600L, "trial", true) },
            persister = { stored = it },
            entitlement = { ProEntitlement(ProAccessStatus.FREE) }
        ).startTrial()

        assertEquals(RedeemResult.Error("token_verify_failed"), result)
        assertEquals(null, stored)
    }

    @Test
    fun `one-tap trial accepts a token a few seconds ahead of the device clock`() = runTest {
        // A bounded 45 s server/device skew is accepted; larger future iat is
        // rejected by the fail-closed test above.
        val nowSeconds = System.currentTimeMillis() / 1000L
        val activatedAt = (nowSeconds - 60L) * 1000L
        val expiresAt = activatedAt + 7L * 24 * 60 * 60 * 1000L
        val transport = FakeTransport(
            trialResponse = RedeemHttpResponse(
                200,
                """{"token":"SKEW-IAT","activatedAt":$activatedAt,"expiresAt":$expiresAt}"""
            )
        )
        var stored: String? = null
        val result = proState(
            transport,
            verifier = { _, _ -> LicenseClaims("pro", "device-fp-123", expiresAt / 1000L, nowSeconds + 45L, "trial", true) },
            persister = { stored = it },
            entitlement = { ProEntitlement(ProAccessStatus.FREE) }
        ).startTrial()

        assertEquals(RedeemResult.TrialStarted, result)
        assertEquals("SKEW-IAT", stored)
    }

    @Test
    fun `one-tap trial rejects a response with a non-seven-day window`() = runTest {
        val nowSeconds = System.currentTimeMillis() / 1000L
        val activatedAt = (nowSeconds - 60L) * 1000L
        val expiresAt = activatedAt + 6L * 24 * 60 * 60 * 1000L
        val transport = FakeTransport(
            trialResponse = RedeemHttpResponse(
                200,
                """{"token":"SIX-DAY-TRIAL","activatedAt":$activatedAt,"expiresAt":$expiresAt}"""
            )
        )
        var stored: String? = null
        val result = proState(
            transport,
            verifier = { _, _ -> LicenseClaims("pro", "device-fp-123", expiresAt / 1000L, nowSeconds, "trial", true) },
            persister = { stored = it },
            entitlement = { ProEntitlement(ProAccessStatus.FREE) }
        ).startTrial()

        assertEquals(RedeemResult.Error("token_verify_failed"), result)
        assertEquals(null, stored)
    }

    @Test
    fun `one-tap trial rejects a valid non-trial token and does not persist`() = runTest {
        val now = System.currentTimeMillis()
        val transport = FakeTransport(
            trialResponse = RedeemHttpResponse(
                200,
                """{"token":"LIFETIME-TOKEN","activatedAt":$now,"expiresAt":${now + 7 * 24 * 60 * 60 * 1000L}}"""
            )
        )
        var stored: String? = null
        val result = proState(
            transport,
            verifier = { _, _ -> LicenseClaims("pro", "device-fp-123", null, now / 1000L, "lifetime", false) },
            persister = { stored = it },
            entitlement = { ProEntitlement(ProAccessStatus.FREE) }
        ).startTrial()

        assertEquals(RedeemResult.Error("token_verify_failed"), result)
        assertEquals(null, stored)
    }

    @Test
    fun `active or expired entitlement cannot start another trial`() = runTest {
        val transport = FakeTransport(response = RedeemHttpResponse(200, "{}"))
        val active = proState(
            transport,
            entitlement = { ProEntitlement(ProAccessStatus.TRIAL_ACTIVE, Long.MAX_VALUE) }
        ).startTrial()
        val expired = proState(
            transport,
            entitlement = { ProEntitlement(ProAccessStatus.TRIAL_EXPIRED, 1L) }
        ).startTrial()

        assertEquals(RedeemResult.Error("already_active"), active)
        assertEquals(RedeemResult.Error("trial_expired"), expired)
        assertTrue(transport.capturedTrialBodies.isEmpty())
    }

    @Test
    fun `blank code is still sent (uppercased to empty)`() = runTest {
        val transport = FakeTransport(RedeemHttpResponse(200, """{"token":"GOOD"}"""))
        proState(transport, verifier = acceptingVerifier(), persister = {}).redeemCode("")
        val sent = transport.capturedBodies.last()
        assertTrue(sent.contains("\"code\":\"\""))
        // (In production the server would reject the blank code; we only pin the client behavior.)
        assertFalse(sent.contains("\"code\":\" \""))
    }
}
