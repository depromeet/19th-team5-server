package com.depromeet.core.resume.repository

import com.depromeet.core.resume.domain.Portfolio
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant

/** 서류는 항상 주인 조건을 붙여 찾는다. 남의 것과 없는 것이 같은 결과(없음)가 된다 (docs/design/resume.md 「공통」) */
interface PortfolioRepository : JpaRepository<Portfolio, Long> {
    fun findByIdAndMemberId(
        id: Long,
        memberId: Long,
    ): Portfolio?

    /** 완료된 것만, 나중에 올린 것 먼저 */
    @Query("select p from Portfolio p where p.memberId = :memberId and p.status = 'COMPLETE' order by p.completedAt desc, p.id desc")
    fun findCompleteOf(memberId: Long): List<Portfolio>

    /** 여러 회원의 완료된 것을 한 번에. 면접관이 면접자 서류를 볼 때 면접자 수만큼 쿼리가 늘지 않게 한다 */
    @Query("select p from Portfolio p where p.memberId in :memberIds and p.status = 'COMPLETE' order by p.completedAt desc, p.id desc")
    fun findCompleteOfAll(memberIds: Collection<Long>): List<Portfolio>

    @Modifying
    @Query(
        "update Portfolio p set p.objectKey = :newKey where p.id = :id and p.memberId = :memberId and p.objectKey = :oldKey and p.status = 'COMPLETE'",
    )
    fun replaceCompleteKey(
        id: Long,
        memberId: Long,
        oldKey: String,
        newKey: String,
    ): Int

    @Query("select p from Portfolio p where p.memberId = :memberId and p.status = 'PENDING' and p.expiresAt <= :now")
    fun findExpiredPending(
        memberId: Long,
        now: Instant,
    ): List<Portfolio>

    /** 완료와 업로드 중을 모두 센다. 상한에 쓴다 */
    fun countByMemberId(memberId: Long): Long

    fun findAllByMemberId(memberId: Long): List<Portfolio>

    /**
     * 완료 표시. 만료 전 `PENDING`일 때만 바꾸므로 같은 요청이 겹쳐도 처음 시각이 남고,
     * 저장소를 보는 사이 만료된 업로드는 완료로 바뀌지 않는다. 0건이면 이미 완료됐거나, 만료됐거나, 지워졌다
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update Portfolio p set p.status = 'COMPLETE', p.completedAt = :now " +
            "where p.id = :id and p.memberId = :memberId and p.status = 'PENDING' and p.expiresAt > :now",
    )
    fun markComplete(
        id: Long,
        memberId: Long,
        now: Instant,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from Portfolio p where p.id = :id and p.memberId = :memberId")
    fun deleteByIdAndMemberId(
        id: Long,
        memberId: Long,
    ): Int

    /** 검증 실패 정리. 그 사이 다른 요청이 완료했다면 지우지 않고 0을 돌려준다 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from Portfolio p where p.id = :id and p.memberId = :memberId and p.status = 'PENDING'")
    fun deletePendingByIdAndMemberId(
        id: Long,
        memberId: Long,
    ): Int

    /** 탈퇴 트랜잭션에서 부른다 (ADR-0024, ADR-0035) */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from Portfolio p where p.memberId = :memberId")
    fun deleteAllByMemberId(memberId: Long): Int

    /** 면접자 예약 자격(RSV-08)에 쓴다. 업로드 중(`PENDING`)은 서류가 아니다 */
    @Query("select count(p) > 0 from Portfolio p where p.memberId = :memberId and p.status = 'COMPLETE'")
    fun existsCompleteOf(memberId: Long): Boolean
}
