package com.depromeet.core.auth.token

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * @property ttl 수명 14일. 로그인 시각부터 세고 재발급해도 늘지 않는다 (ADR-0004)
 * @property cookieName 리프레시 토큰을 담는 쿠키 이름
 * @property rotationGrace ROTATED로 폐기된 옛 토큰이 이 시간 안에 다시 오면 탈취가 아니라 다른 탭의 동시 재발급으로 본다
 */
@ConfigurationProperties("auth.refresh-token")
data class RefreshTokenProperties(
    val ttl: Duration = Duration.ofDays(14),
    val cookieName: String = "refresh_token",
    val rotationGrace: Duration = Duration.ofSeconds(10),
)
