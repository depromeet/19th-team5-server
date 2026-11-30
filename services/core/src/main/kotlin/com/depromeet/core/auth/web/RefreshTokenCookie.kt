package com.depromeet.core.auth.web

import com.depromeet.core.auth.token.IssuedRefreshToken
import com.depromeet.core.auth.token.RefreshTokenProperties
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.ResponseCookie
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration

/**
 * 리프레시 쿠키. JS가 읽지 못하고(HttpOnly), HTTPS로만 가고(Secure),
 * 다른 사이트에서 보낸 요청에는 실리지 않고(SameSite=Strict), 인증 API에만 실린다(Path).
 * localhost는 브라우저가 안전한 출처로 봐서 HTTP여도 Secure 쿠키를 받는다.
 */
@Component
class RefreshTokenCookie(
    private val properties: RefreshTokenProperties,
    private val clock: Clock,
) {
    /** 쿠키 수명은 토큰의 남은 수명과 같다. 재발급해도 만료가 늘지 않으므로 갈수록 짧아진다 */
    fun create(token: IssuedRefreshToken): ResponseCookie {
        val remaining = Duration.between(clock.instant(), token.expiresAt).coerceAtLeast(Duration.ZERO)
        // Max-Age는 초 단위다. 내림하면 발급 직후에도 1초가 깎이므로 올림한다
        val seconds = (remaining.toMillis() + 999) / 1000
        return builder(token.value).maxAge(seconds).build()
    }

    /** 브라우저에서 쿠키를 지운다. 이름·Path가 같아야 지워진다 */
    fun clear(): ResponseCookie = builder("").maxAge(Duration.ZERO).build()

    fun read(request: HttpServletRequest): String? =
        request.cookies
            ?.firstOrNull { it.name == properties.cookieName }
            ?.value
            ?.takeIf { it.isNotBlank() }

    private fun builder(value: String) =
        ResponseCookie
            .from(properties.cookieName, value)
            .httpOnly(true)
            .secure(true)
            .sameSite("Strict")
            .path(PATH)

    companion object {
        const val PATH = "/api/v1/auth"
    }
}
