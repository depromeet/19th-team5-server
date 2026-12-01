package com.depromeet.core.auth.token

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock

/**
 * 교체 결과. 재사용 감지는 예외가 아니라 결과로 돌려준다.
 * 예외를 던지면 트랜잭션이 롤백돼 묶음 폐기도 취소되기 때문이다. 401은 커밋 뒤에 호출하는 쪽이 던진다.
 */
sealed interface RotationResult {
    data class Rotated(
        val memberId: Long,
        val token: IssuedRefreshToken,
    ) : RotationResult

    data object ReuseDetected : RotationResult
}

/**
 * 재발급(교체)과 로그아웃. 흐름은 docs/design/auth.md "재발급", 결정은 ADR-0004.
 */
@Service
class RefreshTokenService(
    private val tokenRepository: RefreshTokenRepository,
    private val familyRepository: RefreshTokenFamilyRepository,
    private val issuer: RefreshTokenIssuer,
    private val properties: RefreshTokenProperties,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * 옛 토큰을 폐기하고 같은 묶음에 새 토큰을 준다. 호출하는 쪽 트랜잭션에서 돈다.
     * 폐기 여부를 만료보다 먼저 본다. 폐기된 옛 토큰은 만료됐어도 탈취 신호다.
     * 재사용을 감지하면 같은 트랜잭션에서 묶음을 폐기하고 [RotationResult.ReuseDetected]를 돌려준다.
     * 별도 트랜잭션(REQUIRES_NEW)으로 폐기하면 요청마다 DB 연결을 2개 잡아 풀이 바닥난다 (ADR-0004).
     */
    @Transactional
    fun rotate(value: String): RotationResult {
        val token = tokenRepository.findByTokenHashForUpdate(RefreshTokenIssuer.hash(value)) ?: throw invalid()
        // 시각은 잠금을 얻은 뒤에 읽는다. 잠금을 기다리는 사이 만료된 토큰을 교체하지 않기 위해서다
        val now = clock.instant()

        val revokedAt = token.revokedAt
        if (revokedAt != null) {
            if (token.revokeReason == RevokeReason.ROTATED && now.isBefore(revokedAt.plus(properties.rotationGrace))) {
                // 다른 탭이 방금 같은 쿠키로 재발급했다. 새 토큰은 주지 않는다
                throw BusinessException(ErrorCode.REFRESH_IN_PROGRESS)
            }
            val revoked = tokenRepository.revokeAliveInFamily(token.familyId, RevokeReason.REUSE_DETECTED, now)
            log.warn("폐기된 리프레시 토큰 재사용: memberId={}, familyId={}, 함께 폐기 {}개", token.memberId, token.familyId, revoked)
            return RotationResult.ReuseDetected
        }
        if (!now.isBefore(token.expiresAt)) throw invalid()

        token.revoke(RevokeReason.ROTATED, now)
        // 만료는 늘리지 않는다. 묶음 전체가 로그인 시각 + 14일에 끝난다 (ADR-0004)
        val next = issuer.issue(token.familyId, token.memberId, now, expiresAt = token.expiresAt)
        return RotationResult.Rotated(token.memberId, next)
    }

    /**
     * 이 토큰의 묶음을 폐기한다. 없는 토큰, 이미 폐기된 토큰이어도 실패하지 않는다.
     * 재발급처럼 행을 먼저 잠근다. 잠그지 않으면 동시에 진행 중인 재발급이 막 만든 새 토큰을
     * 폐기 UPDATE가 보지 못해, 로그아웃했는데도 새 토큰이 살아남는다.
     */
    @Transactional
    fun logout(value: String) {
        val token = tokenRepository.findByTokenHashForUpdate(RefreshTokenIssuer.hash(value)) ?: return
        tokenRepository.revokeAliveInFamily(token.familyId, RevokeReason.LOGOUT, clock.instant())
    }

    /**
     * 비밀번호 변경. 그 회원의 살아 있는 토큰을 모두 폐기한다. 호출하는 쪽 트랜잭션에서 돈다.
     * 같은 순간 다른 기기의 재발급이 저장한 새 토큰은 놓칠 수 있다. 막지 않기로 했다
     * (docs/design/member.md 「알려진 한계: 재발급과 동시에 올 때」).
     */
    fun revokeAllOf(
        memberId: Long,
        reason: RevokeReason,
    ): Int = tokenRepository.revokeAliveByMember(memberId, reason, clock.instant())

    /** 탈퇴. 토큰도 접속 기록이라 폐기 표시 대신 행을 지운다 (ADR-0024). 외래 키 때문에 토큰 → 묶음 순서다 */
    fun deleteAllOf(memberId: Long) {
        tokenRepository.deleteByMemberId(memberId)
        familyRepository.deleteByMemberId(memberId)
    }

    private fun invalid() = BusinessException(ErrorCode.REFRESH_TOKEN_INVALID)
}
