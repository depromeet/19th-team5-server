package com.depromeet.core.resume.repository

import com.depromeet.core.resume.domain.Experience
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query

/** 서류는 항상 주인 조건을 붙여 찾는다. 남의 것과 없는 것이 같은 결과(없음)가 된다 (docs/design/resume.md 「공통」) */
interface ExperienceRepository : JpaRepository<Experience, Long> {
    /** 최근에 시작한 것 먼저, 같은 달이면 나중에 등록한 것 먼저. `idx_experience_member`를 탄다 */
    fun findAllByMemberIdOrderByStartMonthDescIdDesc(memberId: Long): List<Experience>

    /**
     * 수정할 경험을 잠그고 읽는다. 같은 경험을 동시에 고치는 두 요청이 서로 읽은 값으로 검사해
     * 「시작 ≤ 종료」가 깨진 조합을 쓰지 않게 한다. 잠그는 순서는 회원 행 → 서류 행이다 (ADR-0035)
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from Experience e where e.id = :id and e.memberId = :memberId")
    fun findByIdAndMemberIdForUpdate(
        id: Long,
        memberId: Long,
    ): Experience?

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from Experience e where e.id = :id and e.memberId = :memberId")
    fun deleteByIdAndMemberId(
        id: Long,
        memberId: Long,
    ): Int

    /** 탈퇴 트랜잭션에서 부른다 (ADR-0024, ADR-0035) */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from Experience e where e.memberId = :memberId")
    fun deleteAllByMemberId(memberId: Long): Int

    fun existsByMemberId(memberId: Long): Boolean
}
