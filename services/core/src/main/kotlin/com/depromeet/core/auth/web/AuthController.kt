package com.depromeet.core.auth.web

import com.depromeet.core.auth.AuthService
import com.depromeet.core.auth.AuthTokens
import com.depromeet.core.auth.email.EmailSendLimiter
import com.depromeet.core.auth.email.EmailVerificationPurpose
import com.depromeet.core.auth.email.EmailVerificationService
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.web.ClientIpResolver
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.Valid
import jakarta.validation.constraints.AssertTrue
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** 명세: 노션 인증/인가 API 명세 */
@RestController
@RequestMapping("/api/v1/auth")
class AuthController(
    private val authService: AuthService,
    private val emailVerificationService: EmailVerificationService,
    private val refreshTokenCookie: RefreshTokenCookie,
    private val emailSendLimiter: EmailSendLimiter,
    private val clientIpResolver: ClientIpResolver,
) : AuthApi {
    @PostMapping("/email-verifications")
    override fun sendEmailCode(
        @Valid @RequestBody request: SendEmailCodeRequest,
        servletRequest: HttpServletRequest,
    ): ResponseEntity<Void> {
        emailSendLimiter.acquireForCaller(clientIpResolver.resolve(servletRequest))
        emailVerificationService.send(request.email!!, request.purpose!!)
        return ResponseEntity.noContent().build()
    }

    @PostMapping("/email-verifications/confirm")
    override fun confirmEmailCode(
        @Valid @RequestBody request: ConfirmEmailCodeRequest,
    ): ResponseEntity<VerificationTokenResponse> {
        val token = emailVerificationService.confirm(request.email!!, request.purpose!!, request.code!!)
        return ResponseEntity.ok(VerificationTokenResponse(verificationToken = token.value, expiresIn = token.expiresInSeconds))
    }

    @PostMapping("/signup")
    override fun signup(
        @Valid @RequestBody request: SignupRequest,
    ): ResponseEntity<TokenResponse> =
        respond(
            HttpStatus.CREATED,
            authService.signup(request.email!!, request.password!!, request.verificationToken!!, request.privacyConsent!!.version!!),
        )

    /** 새 토큰은 주지 않는다. 현재 브라우저의 리프레시 쿠키도 지우고, 사용자는 다시 로그인한다 */
    @PostMapping("/password-reset")
    override fun resetPassword(
        @Valid @RequestBody request: PasswordResetRequest,
    ): ResponseEntity<Void> {
        authService.resetPassword(request.verificationToken!!, request.newPassword!!)
        return ResponseEntity
            .noContent()
            .header(HttpHeaders.SET_COOKIE, refreshTokenCookie.clear().toString())
            .build()
    }

    @PostMapping("/login")
    override fun login(
        @Valid @RequestBody request: LoginRequest,
    ): ResponseEntity<TokenResponse> = respond(HttpStatus.OK, authService.login(request.email!!, request.password!!))

    /** 요청 본문 없음. 리프레시 쿠키가 자동으로 실린다 */
    @PostMapping("/reissue")
    override fun reissue(request: HttpServletRequest): ResponseEntity<TokenResponse> {
        val refreshToken = refreshTokenCookie.read(request) ?: throw BusinessException(ErrorCode.REFRESH_TOKEN_INVALID)
        return respond(HttpStatus.OK, authService.reissue(refreshToken))
    }

    /** 이미 로그아웃된 상태(쿠키 없음, 폐기된 토큰)여도 204 */
    @PostMapping("/logout")
    override fun logout(request: HttpServletRequest): ResponseEntity<Void> {
        authService.logout(refreshTokenCookie.read(request))
        return ResponseEntity
            .noContent()
            .header(HttpHeaders.SET_COOKIE, refreshTokenCookie.clear().toString())
            .build()
    }

    private fun respond(
        status: HttpStatus,
        tokens: AuthTokens,
    ): ResponseEntity<TokenResponse> =
        ResponseEntity
            .status(status)
            .header(HttpHeaders.SET_COOKIE, refreshTokenCookie.create(tokens.refreshToken).toString())
            .body(TokenResponse(accessToken = tokens.accessToken, expiresIn = tokens.expiresInSeconds))
}

/** 비밀번호 규칙(8~64자, 영문·숫자)은 400 INVALID_PASSWORD_FORMAT으로 따로 알려 주려고 서비스에서 검사한다 */
data class SignupRequest(
    // ASCII만 받는다. 유니코드는 소문자로 바꿀 때 길이가 늘거나 DB의 lower()와 결과가 달라질 수 있다
    @field:NotBlank @field:Email @field:Size(max = 254) @field:Pattern(regexp = "[\\x21-\\x7E]+", message = "영문·숫자·기호로 된 이메일만 쓸 수 있습니다")
    val email: String?,
    @field:NotNull
    val password: String?,
    /** 이메일 인증코드 확인(`POST /auth/email-verifications/confirm`)에서 받은 일회용 토큰. 이메일이 토큰의 이메일과 같아야 한다 */
    @field:NotBlank @field:Size(max = 128)
    val verificationToken: String?,
    /** 개인정보 수집·이용 동의 (policy.md `AUTH-02`). 빠지거나 `agreed`가 true가 아니면 400 */
    @field:NotNull @field:Valid
    val privacyConsent: PrivacyConsentRequest?,
)

/** @property version `GET /api/v1/terms/privacy`에서 받아 사용자에게 보여 준 버전. 지금 버전과 다르면 409 TERMS_VERSION_MISMATCH */
data class PrivacyConsentRequest(
    @field:NotNull @field:AssertTrue
    val agreed: Boolean?,
    @field:NotBlank
    val version: String?,
)

data class SendEmailCodeRequest(
    @field:NotBlank @field:Email @field:Size(max = 254) @field:Pattern(regexp = "[\\x21-\\x7E]+", message = "영문·숫자·기호로 된 이메일만 쓸 수 있습니다")
    val email: String?,
    @field:NotNull
    val purpose: EmailVerificationPurpose?,
)

data class ConfirmEmailCodeRequest(
    @field:NotBlank @field:Email @field:Size(max = 254) @field:Pattern(regexp = "[\\x21-\\x7E]+", message = "영문·숫자·기호로 된 이메일만 쓸 수 있습니다")
    val email: String?,
    @field:NotNull
    val purpose: EmailVerificationPurpose?,
    @field:NotBlank @field:Pattern(regexp = "\\d{6}", message = "숫자 6자리여야 합니다")
    val code: String?,
)

data class PasswordResetRequest(
    @field:NotBlank @field:Size(max = 128)
    val verificationToken: String?,
    /** 비밀번호 규칙(`AUTH-05`)은 400 INVALID_PASSWORD_FORMAT으로 따로 알려 주려고 서비스에서 검사한다 */
    @field:NotNull
    val newPassword: String?,
)

data class VerificationTokenResponse(
    val verificationToken: String,
    val expiresIn: Long,
)

data class LoginRequest(
    @field:NotBlank
    val email: String?,
    @field:NotBlank
    val password: String?,
)

data class TokenResponse(
    val accessToken: String,
    val tokenType: String = "Bearer",
    val expiresIn: Long,
)
