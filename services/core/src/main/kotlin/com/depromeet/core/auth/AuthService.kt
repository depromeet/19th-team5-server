package com.depromeet.core.auth

import com.depromeet.core.auth.jwt.AccessTokenIssuer
import com.depromeet.core.auth.jwt.JwtProperties
import com.depromeet.core.auth.token.IssuedRefreshToken
import com.depromeet.core.auth.token.RefreshTokenIssuer
import com.depromeet.core.auth.token.RefreshTokenService
import com.depromeet.core.auth.token.RevokeReason
import com.depromeet.core.auth.token.RotationResult
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.domain.Member
import com.depromeet.core.member.service.MemberService
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock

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
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    fun signup(
        email: String,
        password: String,
    ): AuthTokens = issue(memberService.signup(email, password))

    /**
     * 비밀번호 확인(느린 해싱)은 트랜잭션 밖에서 한다. 토큰 발급 트랜잭션에서 회원 행을 잠그고 확인한 해시를 다시 비교한다.
     * 확인하는 사이 커밋된 비밀번호 변경·탈퇴가 이 로그인의 새 묶음을 놓치지 않게 하려고 (ADR-0027).
     */
    fun login(
        email: String,
        password: String,
    ): AuthTokens {
        val (member, verifiedHash) = memberService.authenticate(email, password)
        return checkNotNull(
            transaction.execute {
                memberService.lockForLogin(member.id!!, verifiedHash)
                issue(member)
            },
        )
    }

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

    /**
     * 탈퇴. 비밀번호 확인(느린 해싱)은 트랜잭션 밖에서 하고, 개인정보 삭제와 토큰 삭제는 한 트랜잭션이다 (ADR-0024).
     * 다른 기기의 재발급과 몇 밀리초 안에 겹치면 외래 키 에러로 실패할 수 있다. 전체가 롤백되므로 다시 하면 된다
     * (docs/design/member.md 「알려진 한계: 재발급과 동시에 올 때」).
     */
    fun withdraw(
        memberId: Long,
        password: String,
    ) {
        val verifiedHash = verifyPassword(memberId, password)
        transaction.executeWithoutResult {
            memberService.lockVerified(memberId, verifiedHash).withdraw(clock.instant())
            refreshTokenService.deleteAllOf(memberId)
        }
    }

    /**
     * 비밀번호 변경. 해싱 두 번(확인, 새 해시)은 트랜잭션 밖에서 한다.
     * 해시 저장과 토큰 전부 폐기, 새 묶음 발급은 한 트랜잭션이다. 비밀번호만 바뀌고 옛 기기가 남거나 그 반대가 생기지 않는다.
     * 요청한 기기도 옛 토큰이 폐기되므로 새 토큰을 받아 로그인을 이어 간다.
     */
    fun changePassword(
        memberId: Long,
        currentPassword: String,
        newPassword: String,
    ): AuthTokens {
        val verifiedHash = verifyPassword(memberId, currentPassword)
        val newHash = memberService.encodeNewPassword(newPassword)
        return checkNotNull(
            transaction.execute {
                val member = memberService.lockVerified(memberId, verifiedHash)
                member.changePasswordHash(newHash, clock.instant())
                refreshTokenService.revokeAllOf(memberId, RevokeReason.PASSWORD_CHANGED)
                issue(member)
            },
        )
    }

    /** 현재 비밀번호가 맞으면 확인에 쓴 해시를 돌려준다. 틀리면 400 PASSWORD_MISMATCH (401은 프론트가 재발급으로 처리한다) */
    private fun verifyPassword(
        memberId: Long,
        password: String,
    ): String {
        val hash = memberService.getActive(memberId).passwordHash
        if (!memberService.passwordMatches(hash, password)) throw BusinessException(ErrorCode.PASSWORD_MISMATCH)
        return hash!!
    }

    private fun issue(member: Member): AuthTokens =
        AuthTokens(
            accessToken = accessToken(member),
            expiresInSeconds = jwtProperties.accessTokenTtl.seconds,
            refreshToken = refreshTokenIssuer.issueNewFamily(member.id!!),
        )

    private fun accessToken(member: Member): String = accessTokenIssuer.issue(member.id!!, listOf(member.role.name)).value
}
