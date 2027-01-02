package com.depromeet.core.auth

import com.depromeet.core.audit.AuditLogService
import com.depromeet.core.auth.email.EmailVerificationPurpose
import com.depromeet.core.auth.email.EmailVerificationService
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
import com.depromeet.core.notification.service.NotificationService
import com.depromeet.core.reservation.service.AnswerRecordingService
import com.depromeet.core.reservation.service.ReservationService
import com.depromeet.core.reservation.service.RoomRequestService
import com.depromeet.core.resume.service.CoverLetterService
import com.depromeet.core.resume.service.ExperienceService
import com.depromeet.core.resume.service.PortfolioService
import com.depromeet.core.terms.PrivacyTerms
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
    private val emailVerificationService: EmailVerificationService,
    private val accessTokenIssuer: AccessTokenIssuer,
    private val refreshTokenIssuer: RefreshTokenIssuer,
    private val refreshTokenService: RefreshTokenService,
    private val experienceService: ExperienceService,
    private val coverLetterService: CoverLetterService,
    private val portfolioService: PortfolioService,
    private val reservationService: ReservationService,
    private val roomRequestService: RoomRequestService,
    private val answerRecordingService: AnswerRecordingService,
    private val notificationService: NotificationService,
    private val auditLogService: AuditLogService,
    private val privacyTerms: PrivacyTerms,
    private val jwtProperties: JwtProperties,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    /**
     * 이메일 인증을 마친 이메일만 가입한다 (`AUTH-02`). 느린 해싱 전에 처리방침 버전부터 확인한다.
     * 비밀번호 규칙 확인과 해싱은 트랜잭션 밖에서 먼저 한다.
     * 검증 토큰 소비, 회원 저장, 개인정보 동의 저장은 한 트랜잭션이다. 이미 가입한 이메일(409)이면 롤백되어 토큰이 소비되지 않는다.
     */
    fun signup(
        email: String,
        password: String,
        verificationToken: String,
        privacyVersion: String,
    ): AuthTokens {
        privacyTerms.requireCurrent(privacyVersion)
        val hash = memberService.encodeNewPassword(password)
        val member =
            checkNotNull(
                transaction.execute {
                    emailVerificationService.consume(verificationToken, EmailVerificationPurpose.SIGNUP, email)
                    memberService.signupEncoded(email, hash, privacyVersion).also { reservationService.grantSignupTickets(it.id!!) }
                },
            )
        return issue(member)
    }

    /**
     * 이메일 인증 뒤 비밀번호 재설정 (`AUTH-07`). 새 토큰은 발급하지 않고 그 회원의 리프레시 토큰을 모두 폐기한다.
     * 가입하지 않은 이메일의 토큰이어도 토큰만 소비하고 아무것도 바꾸지 않은 채 정상 종료한다 (ADR-0057).
     */
    fun resetPassword(
        verificationToken: String,
        newPassword: String,
    ) {
        val newHash = memberService.encodeNewPassword(newPassword)
        transaction.executeWithoutResult {
            val email = emailVerificationService.consume(verificationToken, EmailVerificationPurpose.PASSWORD_RESET)
            val memberId = memberService.resetPassword(email, newHash) ?: return@executeWithoutResult
            refreshTokenService.revokeAllOf(memberId, RevokeReason.PASSWORD_CHANGED)
        }
    }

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
     * 액세스 토큰 주체를 탈퇴 처리한다. 본인 확인은 토큰에서 하고 비밀번호는 확인하지 않는다.
     * 개인정보 삭제와 토큰 삭제는 한 트랜잭션이다 (ADR-0024).
     */
    fun withdraw(memberId: Long) {
        transaction.executeWithoutResult {
            // 회원 행 FOR UPDATE가 먼저다. 진행 중인 서류 쓰기(FOR SHARE)가 커밋된 뒤에 지우므로 서류가 남지 않는다 (ADR-0035)
            memberService.lockForWithdrawal(memberId).withdraw(clock.instant())
            refreshTokenService.deleteAllOf(memberId)
            experienceService.deleteAllOf(memberId)
            coverLetterService.deleteAllOf(memberId)
            portfolioService.deleteAllOf(memberId)
            roomRequestService.deleteAllOf(memberId)
            answerRecordingService.deleteAllOf(memberId)
            notificationService.deleteAllOf(memberId)
            auditLogService.clearReasonsOf(memberId)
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
