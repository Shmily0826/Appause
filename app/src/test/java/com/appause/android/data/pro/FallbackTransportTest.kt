package com.appause.android.data.pro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Tests for [firstReachableResponse], the order in which activation server
 * addresses are tried. Each "address" here is just a label; the request lambda
 * decides what that address does, so no real network is involved.
 */
class FallbackTransportTest {

    @Test
    fun `primary address answering is used without trying the fallback`() {
        val tried = mutableListOf<String>()
        val response = firstReachableResponse(listOf("primary", "fallback")) { address ->
            tried.add(address)
            RedeemHttpResponse(200, """{"token":"T"}""")
        }
        assertEquals(listOf("primary"), tried)
        assertEquals(200, response.code)
    }

    @Test
    fun `network failure on the primary moves on to the fallback`() {
        val tried = mutableListOf<String>()
        val response = firstReachableResponse(listOf("primary", "fallback")) { address ->
            tried.add(address)
            if (address == "primary") throw SocketTimeoutException("blocked")
            RedeemHttpResponse(200, """{"token":"T"}""")
        }
        assertEquals(listOf("primary", "fallback"), tried)
        assertEquals(200, response.code)
    }

    @Test
    fun `an HTTP error from the primary is returned and not retried`() {
        // The server was reached, so its answer (e.g. invalid code) is final.
        val tried = mutableListOf<String>()
        val response = firstReachableResponse(listOf("primary", "fallback")) { address ->
            tried.add(address)
            RedeemHttpResponse(404, """{"error":"invalid_code"}""")
        }
        assertEquals(listOf("primary"), tried)
        assertEquals(404, response.code)
    }

    @Test
    fun `when every address fails the primary's error is reported`() {
        val primaryError = UnknownHostException("primary dns")
        try {
            firstReachableResponse(listOf("primary", "fallback")) { address ->
                if (address == "primary") throw primaryError
                throw SocketTimeoutException("fallback timeout")
            }
            fail("expected an IOException")
        } catch (e: IOException) {
            assertSame(primaryError, e)
        }
    }

    @Test(expected = IOException::class)
    fun `no addresses at all is a network-level failure`() {
        firstReachableResponse(emptyList<String>()) { RedeemHttpResponse(200, "{}") }
    }
}
