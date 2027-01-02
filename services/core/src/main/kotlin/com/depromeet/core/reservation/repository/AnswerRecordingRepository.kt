package com.depromeet.core.reservation.repository

import com.depromeet.core.reservation.domain.AnswerRecording
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant

interface AnswerRecordingRepository : JpaRepository<AnswerRecording, Long> {
    /** 완료 표시. 검증한 객체 키이고 만료 전 `PENDING`일 때만 바꾼다. 그 사이 다시 시작했으면 키가 달라 0건이다 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "update AnswerRecording a set a.status = 'COMPLETE', a.completedAt = :now " +
            "where a.askedQuestionId = :questionId and a.objectKey = :objectKey and a.status = 'PENDING' and a.expiresAt > :now",
    )
    fun markComplete(
        questionId: Long,
        objectKey: String,
        now: Instant,
    ): Int

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from AnswerRecording a where a.askedQuestionId = :questionId and a.objectKey = :objectKey and a.status = 'PENDING'")
    fun deletePending(
        questionId: Long,
        objectKey: String,
    ): Int

    /** 그 회원이 면접자로 답한 녹음 전부. 탈퇴 삭제가 쓴다 */
    @Query(
        "select a from AnswerRecording a, AskedQuestion q, Reservation v " +
            "where q.id = a.askedQuestionId and v.id = q.intervieweeReservationId and v.memberId = :memberId",
    )
    fun findAllByMember(memberId: Long): List<AnswerRecording>
}
