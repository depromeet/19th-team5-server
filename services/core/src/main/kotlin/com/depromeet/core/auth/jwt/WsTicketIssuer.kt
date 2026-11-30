package com.depromeet.core.auth.jwt

import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm
import org.springframework.security.oauth2.jwt.JwsHeader
import org.springframework.security.oauth2.jwt.JwtClaimsSet
import org.springframework.security.oauth2.jwt.JwtEncoder
import org.springframework.security.oauth2.jwt.JwtEncoderParameters
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

data class WsTicket(
    val value: String,
    val expiresAt: Instant,
)

/**
 * realtime WebSocket 연결에 한 번만 쓰는 티켓을 발급한다 (ADR-0007).
 * 액세스 토큰과 `typ`, `aud`가 달라서 서로 바꿔 쓸 수 없다. 한 번만 쓰게 하는 것(`jti` 기억)은 realtime이 맡는다.
 */
@Component
class WsTicketIssuer(
    private val encoder: JwtEncoder,
    private val keys: SigningKeys,
    private val properties: JwtProperties,
    private val clock: Clock,
) {
    fun issue(memberId: String): WsTicket {
        val now = clock.instant().truncatedTo(ChronoUnit.SECONDS)
        val expiresAt = now.plus(properties.wsTicketTtl)
        val header =
            JwsHeader
                .with(SignatureAlgorithm.RS256)
                .type(TYPE)
                .keyId(keys.signing.keyID)
                .build()
        val claims =
            JwtClaimsSet
                .builder()
                .issuer(properties.issuer)
                .audience(listOf(properties.wsTicketAudience))
                .subject(memberId)
                .issuedAt(now)
                .expiresAt(expiresAt)
                .id(UUID.randomUUID().toString())
                .build()
        val value = encoder.encode(JwtEncoderParameters.from(header, claims)).tokenValue
        return WsTicket(value, expiresAt)
    }

    companion object {
        const val TYPE = "ws-ticket+jwt"
    }
}
