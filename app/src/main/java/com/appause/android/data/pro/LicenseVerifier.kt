package com.appause.android.data.pro

import org.json.JSONObject
import org.json.JSONException
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * The claims we care about, extracted from a verified license JWT.
 *
 * @param tier should be "pro" for a paid unlock.
 * @param device optional fingerprint the token is bound to. If present, it MUST
 *   match this device's fingerprint (see [DeviceKeyStore]). null/empty means
 *   the token is not device-bound (used by the DEV test token).
 * @param exp expiry in seconds since epoch, or null for a non-expiring (buyout) license.
 * @param iat issued-at in seconds since epoch, or null.
 * @param jti unique token id, useful for one-time redemption auditing server-side.
 */
data class LicenseClaims(
    val tier: String,
    val device: String?,
    val exp: Long?,
    val iat: Long?,
    val jti: String?,
    val trial: Boolean = false
)

internal sealed interface LicenseVerification {
    data class Valid(val claims: LicenseClaims) : LicenseVerification
    data class Rejected(val reason: String) : LicenseVerification
}

/**
 * LicenseVerifier — verifies an Appause Pro license token (JWT, RS256) entirely
 * on-device. No network call, no dependency on a JWT library.
 *
 * Verification steps:
 * 1. The token has three base64url parts (header.payload.signature).
 * 2. The header algorithm is "RS256".
 * 3. The signature verifies against [serverPublicKey] using SHA256withRSA.
 * 4. The payload "tier" is "pro".
 * 5. The token is not expired ("exp" claim, if present).
 * 6. If the token carries a "device" claim, it matches this device's fingerprint.
 */
object LicenseVerifier {

    /** Parse an RSA public key from a PEM string (stripping headers/whitespace). */
    fun parsePublicKey(pem: String): PublicKey {
        val clean = pem
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace("\\s".toRegex(), "")
        // java.util.Base64 (not android.util.Base64) so this class runs in
        // plain JVM unit tests too; available since API 26 = our minSdk.
        val bytes = java.util.Base64.getDecoder().decode(clean)
        val spec = X509EncodedKeySpec(bytes)
        return KeyFactory.getInstance("RSA").generatePublic(spec)
    }

    /** Decode a base64url string, tolerating missing padding. */
    fun base64UrlDecode(input: String): ByteArray {
        // The URL decoder accepts base64url characters and missing padding,
        // which is exactly what JWT segments use.
        return java.util.Base64.getUrlDecoder().decode(input)
    }

    private fun decodeJsonSegment(segment: String): JSONObject {
        return JSONObject(String(base64UrlDecode(segment), Charsets.UTF_8))
    }

    /**
     * Verifies a license token and applies the requested device-binding policy.
     * When [requireDeviceBinding] is false, the device claim is optional for
     * development/test tokens, but a present nonblank claim must still match
     * [deviceFingerprint]. When it is true, the token must contain a nonblank
     * device claim that matches [deviceFingerprint].
     *
     * @return the parsed [LicenseClaims] when the token and binding policy are
     *   valid, or null if any verification step fails.
     */
    fun verify(
        token: String,
        serverPublicKey: PublicKey,
        deviceFingerprint: String,
        requireDeviceBinding: Boolean = false,
        checkExpiry: Boolean = true
    ): LicenseClaims? =
        (verifyWithReason(token, serverPublicKey, deviceFingerprint, requireDeviceBinding, checkExpiry)
            as? LicenseVerification.Valid)?.claims

    internal fun verifyWithReason(
        token: String,
        serverPublicKey: PublicKey,
        deviceFingerprint: String,
        requireDeviceBinding: Boolean,
        checkExpiry: Boolean = true
    ): LicenseVerification {
        return try {
            verifyTokenParts(token, serverPublicKey, deviceFingerprint, requireDeviceBinding, checkExpiry)
        } catch (_: IllegalArgumentException) {
            LicenseVerification.Rejected("license_format_invalid")
        } catch (_: JSONException) {
            LicenseVerification.Rejected("license_format_invalid")
        } catch (_: Exception) {
            LicenseVerification.Rejected("token_verify_failed")
        }
    }

    private fun verifyTokenParts(
        token: String,
        serverPublicKey: PublicKey,
        deviceFingerprint: String,
        requireDeviceBinding: Boolean,
        checkExpiry: Boolean
    ): LicenseVerification {
        val parts = token.trim().split(".")
        if (parts.size != 3) return LicenseVerification.Rejected("license_format_invalid")

        // 1+2. Header must declare RS256.
        val header = decodeJsonSegment(parts[0])
        if (header.optString("alg") != "RS256") return LicenseVerification.Rejected("license_format_invalid")

        // 3. Signature check.
        val signingInput = "${parts[0]}.${parts[1]}".toByteArray(Charsets.UTF_8)
        val signature = base64UrlDecode(parts[2])
        val verifier = Signature.getInstance("SHA256withRSA")
        verifier.initVerify(serverPublicKey)
        verifier.update(signingInput)
        if (!verifier.verify(signature)) return LicenseVerification.Rejected("license_signature_invalid")

        // 4-6. Payload claims.
        val payload = decodeJsonSegment(parts[1])
        val tier = payload.optString("tier", "")
        if (tier != "pro") return LicenseVerification.Rejected("license_format_invalid")

        val exp = if (payload.has("exp")) payload.getLong("exp") else null
        if (checkExpiry && exp != null && System.currentTimeMillis() / 1000L > exp) {
            return LicenseVerification.Rejected("license_expired")
        }

        val device = if (payload.has("device")) payload.getString("device") else null
        if (requireDeviceBinding && device.isNullOrBlank()) {
            return LicenseVerification.Rejected("license_binding_missing")
        }
        if (!device.isNullOrBlank() && device != deviceFingerprint) {
            return LicenseVerification.Rejected("license_device_mismatch")
        }

        val iat = if (payload.has("iat")) payload.getLong("iat") else null
        val jti = if (payload.has("jti")) payload.getString("jti") else null
        val trial = payload.optBoolean("trial", false)

        return LicenseVerification.Valid(LicenseClaims(tier, device, exp, iat, jti, trial))
    }
}
