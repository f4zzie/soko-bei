package ke.sokobei.it

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.http.HttpHeaders
import ke.sokobei.config.AppConfig
import ke.sokobei.shared.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class SessionSecurityIT {
    private val defaultAllowList: (AppConfig) -> AppConfig = { it.copy(devOtpPhones = AppConfig.DEFAULT_DEV_OTP_PHONES) }

    @Test fun `dev code is refused for a number outside the allow-list even in DEV_MODE`() = withEnv(devMode = true, tweak = defaultAllowList) {
        val r = client.post("/v1/auth/otp/verify") { jsonBody(OtpVerifyRequest("0712345678", "000000")) }
        assertEquals(401, r.status.value)
        assertEquals(0, mcount("users"))
    }

    @Test fun `dev code works for the synthetic demo numbers`() = withEnv(devMode = true, tweak = defaultAllowList) {
        listOf("0700002000", "0700002039", "0700900105").forEach { phone ->
            val r = client.post("/v1/auth/otp/verify") { jsonBody(OtpVerifyRequest(phone, "000000")) }
            assertEquals(200, r.status.value, phone)
        }
    }

    @Test fun `a real code still works in DEV_MODE for numbers outside the allow-list`() = withEnv(devMode = true, tweak = defaultAllowList) {
        client.post("/v1/auth/otp/request") { jsonBody(OtpRequest("0712345678")) }
        val r = client.post("/v1/auth/otp/verify") { jsonBody(OtpVerifyRequest("0712345678", sms.lastCode())) }
        assertEquals(200, r.status.value)
    }

    @Test fun `each refresh returns a new refresh token and the old one stops working`() = withEnv {
        val l = login()
        val first: AccessTokenResponse = client.post("/v1/auth/refresh") { jsonBody(RefreshRequest(l.tokens.refreshToken)) }.json()
        val second: AccessTokenResponse = client.post("/v1/auth/refresh") { jsonBody(RefreshRequest(first.refreshToken!!)) }.json()
        assertNotEquals(first.refreshToken, second.refreshToken)
        assertEquals(200, get("/v1/me", second.accessToken).status.value)
    }

    @Test fun `replaying a used refresh token revokes every session of that user`() = withEnv {
        val l = login()
        val other = login()
        val rotated: AccessTokenResponse = client.post("/v1/auth/refresh") { jsonBody(RefreshRequest(l.tokens.refreshToken)) }.json()

        // An attacker replays the stolen original.
        assertEquals(401, client.post("/v1/auth/refresh") { jsonBody(RefreshRequest(l.tokens.refreshToken)) }.status.value)
        // The legitimate user's newer token is revoked too, so whoever holds the copy is locked out.
        assertEquals(401, client.post("/v1/auth/refresh") { jsonBody(RefreshRequest(rotated.refreshToken!!)) }.status.value)
        // Other users are untouched.
        assertEquals(200, client.post("/v1/auth/refresh") { jsonBody(RefreshRequest(other.tokens.refreshToken)) }.status.value)
    }

    @Test fun `metrics are disabled without a token`() = withEnv {
        assertEquals(404, client.get("/metrics").status.value)
        assertEquals(404, client.get("/metrics") { header(HttpHeaders.Authorization, "Bearer ") }.status.value)
    }

    @Test fun `metrics need the configured bearer token`() = withEnv(tweak = { it.copy(metricsToken = "m".repeat(40)) }) {
        assertEquals(404, client.get("/metrics").status.value)
        assertEquals(404, client.get("/metrics") { header(HttpHeaders.Authorization, "Bearer wrong") }.status.value)
        assertEquals(200, client.get("/metrics") { header(HttpHeaders.Authorization, "Bearer " + "m".repeat(40)) }.status.value)
    }
}
