package com.depromeet.core.reservation.repository

import com.depromeet.core.reservation.domain.InterviewQuestion
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant

/** 내 질문 보관함의 질문 한 줄. [intervieweeOrder]는 이 방 면접자(취소·탈퇴 제외)를 예약 ID 순으로 센 1부터의 순번이다 */
interface ArchivedQuestion {
    val roomId: Long
    val startsAt: Instant
    val intervieweeReservationId: Long
    val intervieweeOrder: Long
    val question: String
    val intent: String
    val answerGuide: String?
}

interface InterviewQuestionRepository : JpaRepository<InterviewQuestion, Long> {
    /** 면접관 한 명이 면접자 한 명을 위해 준비한 질문을 화면 순서대로 */
    fun findAllByInterviewerReservationIdAndIntervieweeReservationIdOrderByPosition(
        interviewerReservationId: Long,
        intervieweeReservationId: Long,
    ): List<InterviewQuestion>

    /** 목록 전체를 바꾸려고 기존 질문을 지운다. 새 질문을 넣기 전에 DB에 반영한다 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "delete from InterviewQuestion q where q.interviewerReservationId = :interviewerReservationId " +
            "and q.intervieweeReservationId = :intervieweeReservationId",
    )
    fun deleteSheet(
        interviewerReservationId: Long,
        intervieweeReservationId: Long,
    ): Int

    /**
     * 내가 면접관으로 쓴 질문 전체. 방 시작이 [since] 이후인 것만, 최근 방부터, 같은 방에서는 면접자 순서와 화면 순서대로.
     * 취소된 방·취소한 예약·취소하거나 탈퇴한 면접자의 질문은 뺀다. 질문 쓰기 API가 그 대상을 404로 막는 것과 같은 기준이다.
     */
    @Query(
        value =
            """
            SELECT r.room_id AS roomId, ir.starts_at AS startsAt, q.interviewee_reservation_id AS intervieweeReservationId,
                   (SELECT count(*) FROM reservation t2 JOIN member m2 ON m2.id = t2.member_id
                    WHERE t2.room_id = r.room_id AND t2.role = 'INTERVIEWEE' AND t2.status <> 'CANCELED'
                      AND m2.status <> 'WITHDRAWN' AND t2.id <= t.id) AS intervieweeOrder,
                   q.question AS question, q.intent AS intent, q.answer_guide AS answerGuide
            FROM interview_question q
            JOIN reservation r ON r.id = q.interviewer_reservation_id
            JOIN interview_room ir ON ir.id = r.room_id
            JOIN reservation t ON t.id = q.interviewee_reservation_id
            JOIN member m ON m.id = t.member_id
            WHERE r.member_id = :memberId AND r.role = 'INTERVIEWER' AND r.status <> 'CANCELED'
              AND ir.canceled_at IS NULL AND ir.starts_at >= :since
              AND t.status <> 'CANCELED' AND m.status <> 'WITHDRAWN'
            ORDER BY ir.starts_at DESC, ir.id DESC, q.interviewee_reservation_id, q.position
            """,
        nativeQuery = true,
    )
    fun findArchive(
        memberId: Long,
        since: Instant,
    ): List<ArchivedQuestion>
}
