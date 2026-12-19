package com.depromeet.core.resume.repository

import com.depromeet.core.resume.domain.CoverLetter
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query

/** 서류는 항상 주인 조건을 붙여 찾는다. 남의 것과 없는 것이 같은 결과(없음)가 된다 (docs/design/resume.md 「공통」) */
interface CoverLetterRepository : JpaRepository<CoverLetter, Long> {
    /** 등록한 순서대로 (정책 DOC-03). `idx_cover_letter_member`를 거꾸로 훑는다 */
    fun findAllByMemberIdOrderByIdAsc(memberId: Long): List<CoverLetter>

    fun findByIdAndMemberId(
        id: Long,
        memberId: Long,
    ): CoverLetter?

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from CoverLetter c where c.id = :id and c.memberId = :memberId")
    fun deleteByIdAndMemberId(
        id: Long,
        memberId: Long,
    ): Int

    /** 탈퇴 트랜잭션에서 부른다 (ADR-0024, ADR-0035) */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from CoverLetter c where c.memberId = :memberId")
    fun deleteAllByMemberId(memberId: Long): Int

    fun existsByMemberId(memberId: Long): Boolean
}
