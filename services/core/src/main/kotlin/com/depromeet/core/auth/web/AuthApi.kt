package com.depromeet.core.auth.web

import com.depromeet.core.global.error.ErrorCode.DUPLICATE_EMAIL
import com.depromeet.core.global.error.ErrorCode.EMAIL_CODE_COOLDOWN
import com.depromeet.core.global.error.ErrorCode.EMAIL_CODE_DAILY_LIMIT
import com.depromeet.core.global.error.ErrorCode.EMAIL_CODE_EXPIRED
import com.depromeet.core.global.error.ErrorCode.EMAIL_CODE_MISMATCH
import com.depromeet.core.global.error.ErrorCode.INVALID_CREDENTIALS
import com.depromeet.core.global.error.ErrorCode.INVALID_PASSWORD_FORMAT
import com.depromeet.core.global.error.ErrorCode.INVALID_REQUEST
import com.depromeet.core.global.error.ErrorCode.REFRESH_IN_PROGRESS
import com.depromeet.core.global.error.ErrorCode.REFRESH_TOKEN_INVALID
import com.depromeet.core.global.error.ErrorCode.TERMS_VERSION_MISMATCH
import com.depromeet.core.global.error.ErrorCode.TOO_MANY_REQUESTS
import com.depromeet.core.global.error.ErrorCode.VERIFICATION_TOKEN_INVALID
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
    @Operation(
        summary = "이메일 인증코드 발송",
        description =
            "회원가입(SIGNUP)이나 비밀번호 찾기(PASSWORD_RESET)용 6자리 코드를 이메일로 보낸다. 유효 5분, 재발송 쿨타임 60초, 이메일·용도별 하루 5회. " +
                "SIGNUP은 이미 가입된 이메일이면 DUPLICATE_EMAIL이다. " +
                "PASSWORD_RESET은 가입 여부와 관계없이 같은 204를 주고, 가입되지 않은 이메일에는 메일만 가지 않는다. " +
                "주소와 무관하게 호출자별·전체 요청 제한도 있다(TOO_MANY_REQUESTS). " +
                "EMAIL_CODE_COOLDOWN과 TOO_MANY_REQUESTS에는 Retry-After(초) 헤더가 붙는다",
    )
    @ApiResponse(responseCode = "204", description = "발송 요청 성공(메일이 가지 않았을 수도 있다)")
    @ApiErrorCodes(INVALID_REQUEST, DUPLICATE_EMAIL, EMAIL_CODE_COOLDOWN, EMAIL_CODE_DAILY_LIMIT, TOO_MANY_REQUESTS)
    fun sendEmailCode(
        request: SendEmailCodeRequest,
        servletRequest: HttpServletRequest,
    ): ResponseEntity<Void>

    @Operation(
        summary = "이메일 인증코드 확인",
        description =
            "코드가 맞으면 일회용 verificationToken을 준다(유효 10분, 이메일·용도에 묶임). signup이나 password-reset에 넘긴다. " +
                "코드는 5번까지 틀릴 수 있고 그 뒤에는 맞는 코드도 무효라 다시 받아야 한다",
    )
    @ApiResponse(responseCode = "200", description = "인증 성공")
    @ApiErrorCodes(INVALID_REQUEST, EMAIL_CODE_MISMATCH, EMAIL_CODE_EXPIRED)
    fun confirmEmailCode(request: ConfirmEmailCodeRequest): ResponseEntity<VerificationTokenResponse>

    @Operation(
        summary = "회원가입",
        description = "이메일 인증을 마친 verificationToken이 필요하다. 가입 직후 로그인 상태다. 받은 액세스 토큰으로 온보딩을 부른다",
    )
    @ApiResponse(responseCode = "201", description = "가입 성공", headers = [Header(name = "Set-Cookie", description = SET_REFRESH_COOKIE)])
    @ApiErrorCodes(INVALID_REQUEST, INVALID_PASSWORD_FORMAT, VERIFICATION_TOKEN_INVALID, DUPLICATE_EMAIL, TERMS_VERSION_MISMATCH)
    fun signup(request: SignupRequest): ResponseEntity<TokenResponse>

    @Operation(
        summary = "비밀번호 재설정",
        description =
            "이메일 인증(PASSWORD_RESET)을 마친 verificationToken과 새 비밀번호를 받는다. 그 회원의 모든 기기가 로그아웃되고 새 토큰은 주지 않는다. " +
                "가입하지 않은 이메일의 토큰이어도 같은 204다",
    )
    @ApiResponse(responseCode = "204", description = "재설정 성공", headers = [Header(name = "Set-Cookie", description = CLEAR_REFRESH_COOKIE)])
    @ApiErrorCodes(INVALID_REQUEST, INVALID_PASSWORD_FORMAT, VERIFICATION_TOKEN_INVALID)
    fun resetPassword(request: PasswordResetRequest): ResponseEntity<Void>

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
