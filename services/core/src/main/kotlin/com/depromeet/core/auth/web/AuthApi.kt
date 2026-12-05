package com.depromeet.core.auth.web

import com.depromeet.core.global.error.ErrorCode.DUPLICATE_EMAIL
import com.depromeet.core.global.error.ErrorCode.INVALID_CREDENTIALS
import com.depromeet.core.global.error.ErrorCode.INVALID_PASSWORD_FORMAT
import com.depromeet.core.global.error.ErrorCode.INVALID_REQUEST
import com.depromeet.core.global.error.ErrorCode.REFRESH_IN_PROGRESS
import com.depromeet.core.global.error.ErrorCode.REFRESH_TOKEN_INVALID
import com.depromeet.core.global.openapi.ApiErrorCodes
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.headers.Header
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.ResponseEntity

/** [AuthController]의 API 문서. 명세: 노션 인증/인가 API 명세 */
@Tag(
    name = "인증",
    description = "회원가입·로그인과 토큰 재발급. 액세스 토큰은 응답 본문으로, 리프레시 토큰은 HttpOnly 쿠키로 준다",
)
interface AuthApi {
    @Operation(summary = "회원가입", description = "가입 직후 로그인 상태다. 받은 액세스 토큰으로 온보딩을 부른다")
    @ApiResponse(responseCode = "201", description = "가입 성공", headers = [Header(name = "Set-Cookie", description = SET_REFRESH_COOKIE)])
    @ApiErrorCodes(INVALID_REQUEST, INVALID_PASSWORD_FORMAT, DUPLICATE_EMAIL)
    fun signup(request: SignupRequest): ResponseEntity<TokenResponse>

    @Operation(summary = "로그인", description = "없는 이메일, 틀린 비밀번호, 탈퇴 회원은 모두 같은 INVALID_CREDENTIALS다")
    @ApiResponse(responseCode = "200", description = "로그인 성공", headers = [Header(name = "Set-Cookie", description = SET_REFRESH_COOKIE)])
    @ApiErrorCodes(INVALID_REQUEST, INVALID_CREDENTIALS)
    fun login(request: LoginRequest): ResponseEntity<TokenResponse>

    @Operation(
        summary = "액세스 토큰 재발급",
        description =
            "요청 본문 없음. 리프레시 쿠키를 보낸다. API가 401 TOKEN_EXPIRED를 주면 이걸 부르고 원래 요청을 다시 보낸다. " +
                "쿠키 수명은 늘어나지 않는다(로그인부터 14일)",
    )
    @ApiResponse(responseCode = "200", description = "재발급 성공", headers = [Header(name = "Set-Cookie", description = SET_REFRESH_COOKIE)])
    @ApiErrorCodes(REFRESH_TOKEN_INVALID, REFRESH_IN_PROGRESS)
    fun reissue(request: HttpServletRequest): ResponseEntity<TokenResponse>

    @Operation(summary = "로그아웃", description = "요청 본문 없음. 이미 로그아웃된 상태(쿠키 없음, 폐기된 토큰)여도 204다")
    @ApiResponse(responseCode = "204", description = "로그아웃 성공", headers = [Header(name = "Set-Cookie", description = CLEAR_REFRESH_COOKIE)])
    fun logout(request: HttpServletRequest): ResponseEntity<Void>
}

internal const val SET_REFRESH_COOKIE =
    "리프레시 토큰. `refresh_token=...; Path=/api/v1/auth; Max-Age=남은 수명; Secure; HttpOnly; SameSite=Strict`"
internal const val CLEAR_REFRESH_COOKIE = "리프레시 쿠키 삭제. `refresh_token=; Max-Age=0; Path=/api/v1/auth`"
