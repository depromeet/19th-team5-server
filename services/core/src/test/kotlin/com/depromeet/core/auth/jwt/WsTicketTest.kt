package com.depromeet.core.auth.jwt

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jwt.SignedJWT
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.security.oauth2.jwt.JwtException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * WebSocket 티켓 발급. 형식은 docs/design/auth.md "토큰 세 가지"와 ADR-0007을 따른다.
 */
class WsTicketTest {
    private val properties =
        JwtProperties(issuer = "https://api.test", audience = "https://api.test", wsTicketAudience = "wss://rt.test")
    private val key = TestKeys.rsa("2026-11-key1")
    private val keys = SigningKeys(listOf(key), signingKid = "2026-11-key1")
    private val config = JwtConfig()
    private val now = Instant.parse("2026-11-30T10:00:00.700Z")
    private val issuer = WsTicketIssuer(config.jwtEncoder(keys), keys, properties, Clock.fixed(now, ZoneOffset.UTC))

    @Test
    fun `티켓은 ws-ticket+jwt 타입이고 realtime을 aud로 30초 동안 유효하다`() {
        val ticket = issuer.issue("123")

        val jwt = SignedJWT.parse(ticket.value)
        assertThat(jwt.verify(RSASSAVerifier(key.toRSAPublicKey()))).isTrue()
        assertThat(jwt.header.algorithm).isEqualTo(JWSAlgorithm.RS256)
        assertThat(jwt.header.type).isEqualTo(JOSEObjectType("ws-ticket+jwt"))
        assertThat(jwt.header.keyID).isEqualTo("2026-11-key1")

        val claims = jwt.jwtClaimsSet
        assertThat(claims.issuer).isEqualTo("https://api.test")
        assertThat(claims.audience).containsExactly("wss://rt.test")
        assertThat(claims.subject).isEqualTo("123")
        assertThat(claims.jwtid).isNotBlank()
        // JWT 시각은 초 단위라 밀리초를 버린다
        assertThat(claims.issueTime.toInstant()).isEqualTo(Instant.parse("2026-11-30T10:00:00Z"))
        assertThat(Duration.between(claims.issueTime.toInstant(), claims.expirationTime.toInstant()))
            .isEqualTo(Duration.ofSeconds(30))
        assertThat(ticket.expiresAt).isEqualTo(claims.expirationTime.toInstant())
    }

    @Test
    fun `개인정보와 역할은 넣지 않는다`() {
        val claims =
            SignedJWT
                .parse(issuer.issue("1").value)
                .jwtClaimsSet.claims.keys

        assertThat(claims).containsExactlyInAnyOrder("iss", "aud", "sub", "iat", "exp", "jti")
    }

    @Test
    fun `티켓마다 jti가 다르다`() {
        val first = SignedJWT.parse(issuer.issue("1").value).jwtClaimsSet.jwtid
        val second = SignedJWT.parse(issuer.issue("1").value).jwtClaimsSet.jwtid

        assertThat(first).isNotEqualTo(second)
    }

    @Test
    fun `티켓을 액세스 토큰으로 쓸 수 없다`() {
        val decoder = config.jwtDecoder(keys, properties)

        assertThatThrownBy { decoder.decode(issuer.issue("1").value) }.isInstanceOf(JwtException::class.java)
    }
}
