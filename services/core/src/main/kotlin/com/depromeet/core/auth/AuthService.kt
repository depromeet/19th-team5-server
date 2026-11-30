package com.depromeet.core.auth

import com.depromeet.core.auth.jwt.AccessTokenIssuer
import com.depromeet.core.auth.jwt.JwtProperties
import com.depromeet.core.auth.token.IssuedRefreshToken
import com.depromeet.core.auth.token.RefreshTokenIssuer
import com.depromeet.core.auth.token.RefreshTokenService
import com.depromeet.core.auth.token.RotationResult
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.Member
import com.depromeet.core.member.MemberService
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

data class AuthTokens(
    val accessToken: String,
    val expiresInSeconds: Long,
    val refreshToken: IssuedRefreshToken,
)

/**
 * 가입·로그인에 성공하면 액세스 토큰과 새 묶음의 리프레시 토큰을 준다.
 * 가입은 회원 저장과 토큰 저장의 트랜잭션을 나눈다. 토큰 저장이 실패해도 가입은 남고, 다시 로그인하면 된다.
 */
@Service
class AuthService(
    private val memberService: MemberService,
    private val accessTokenIssuer: AccessTokenIssuer,
    private val refreshTokenIssuer: RefreshTokenIssuer,
    private val refreshTokenService: RefreshTokenService,
    private val jwtProperties: JwtProperties,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    fun signup(
        email: String,
        password: String,
    ): AuthTokens = issue(memberService.signup(email, password))

    fun login(
        email: String,
        password: String,
    ): AuthTokens = issue(memberService.authenticate(email, password))

    /**
     * 리프레시 토큰 교체와 회원 확인을 한 트랜잭션에서 한다. 탈퇴 회원이면 예외로 교체도 롤백된다.
     * 재사용 감지는 예외 없이 트랜잭션을 끝내 묶음 폐기를 커밋하고, 커밋 뒤에 401을 던진다 (ADR-0004).
     */
    fun reissue(refreshToken: String): AuthTokens =
        transaction.execute {
            when (val result = refreshTokenService.rotate(refreshToken)) {
                RotationResult.ReuseDetected -> {
                    null
                }

                is RotationResult.Rotated -> {
                    val member = memberService.findActive(result.memberId) ?: throw BusinessException(ErrorCode.REFRESH_TOKEN_INVALID)
                    AuthTokens(accessToken(member), jwtProperties.accessTokenTtl.seconds, result.token)
                }
            }
        } ?: throw BusinessException(ErrorCode.REFRESH_TOKEN_INVALID)

    fun logout(refreshToken: String?) {
        refreshToken?.let(refreshTokenService::logout)
    }

    private fun issue(member: Member): AuthTokens =
        AuthTokens(
            accessToken = accessToken(member),
            expiresInSeconds = jwtProperties.accessTokenTtl.seconds,
            refreshToken = refreshTokenIssuer.issueNewFamily(member.id!!),
        )

    private fun accessToken(member: Member): String = accessTokenIssuer.issue(member.id!!, listOf(member.role.name)).value
}
