package com.depromeet.core.auth.token

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant
import java.util.UUID

interface RefreshTokenRepository : JpaRepository<RefreshToken, Long> {
    fun findByTokenHash(tokenHash: String): RefreshToken?

    /**
     * 재발급용. 행을 잠가 같은 토큰으로 온 두 요청이 둘 다 "살아 있다"고 읽지 못하게 한다 (ADR-0004).
     * 잠그지 않으면 둘 다 새 토큰을 받아 묶음이 두 갈래로 갈라진다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from RefreshToken t where t.tokenHash = :tokenHash")
    fun findByTokenHashForUpdate(tokenHash: String): RefreshToken?

    /**
     * 묶음의 살아 있는 토큰을 모두 폐기한다. 이미 폐기된 행은 건드리지 않아 원래 폐기 사유와 시각을 남긴다.
     */
    @Modifying
    @Query(
        """
        update RefreshToken t set t.revokedAt = :now, t.revokeReason = :reason
        where t.familyId = :familyId and t.revokedAt is null
        """,
    )
    fun revokeAliveInFamily(
        familyId: UUID,
        reason: RevokeReason,
        now: Instant,
    ): Int

    /** 회원의 살아 있는 토큰을 모두 폐기한다. 이미 폐기된 행의 사유와 시각은 그대로 둔다 */
    @Modifying
    @Query(
        """
        update RefreshToken t set t.revokedAt = :now, t.revokeReason = :reason
        where t.memberId = :memberId and t.revokedAt is null
        """,
    )
    fun revokeAliveByMember(
        memberId: Long,
        reason: RevokeReason,
        now: Instant,
    ): Int

    @Modifying
    @Query("delete from RefreshToken t where t.memberId = :memberId")
    fun deleteByMemberId(memberId: Long): Int
}

interface RefreshTokenFamilyRepository : JpaRepository<RefreshTokenFamily, UUID> {
    @Modifying
    @Query("delete from RefreshTokenFamily f where f.memberId = :memberId")
    fun deleteByMemberId(memberId: Long): Int
}
