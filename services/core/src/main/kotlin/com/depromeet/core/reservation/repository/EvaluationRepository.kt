package com.depromeet.core.reservation.repository

import com.depromeet.core.reservation.domain.Evaluation
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

/** 면접관이 평가해야 하는 면접자 한 명과 그 면접관이 냈는지 */
interface EvaluationTarget {
    val id: Long
    val memberId: Long
    val nickname: String?
    val submitted: Boolean
}

interface EvaluationRepository : JpaRepository<Evaluation, Long> {
    fun existsByInterviewerReservationIdAndIntervieweeReservationId(
        interviewerReservationId: Long,
        intervieweeReservationId: Long,
    ): Boolean

    /** 이 면접자 예약이 받은 평가표를 낸 면접관 예약 ID 순으로. 키워드는 지연 로딩이라 트랜잭션 안에서 읽는다 */
    fun findAllByIntervieweeReservationIdOrderByInterviewerReservationId(intervieweeReservationId: Long): List<Evaluation>

    /**
     * 이 방에서 면접관이 맡은 면접자: 취소되지 않았고 탈퇴하지 않은 면접자 예약 전부 (예약 ID 순).
     * `submitted`는 [interviewerReservationId] 면접관이 이미 평가표를 냈는지. 탈퇴한 면접자는 빠진다 (ACC-13).
     */
    @Query(
        value =
            """
            SELECT t.id AS id, t.member_id AS memberId, m.nickname AS nickname,
                   EXISTS (
                       SELECT 1 FROM evaluation e
                       WHERE e.interviewer_reservation_id = :interviewerReservationId AND e.interviewee_reservation_id = t.id
                   ) AS submitted
            FROM reservation t JOIN member m ON m.id = t.member_id
            WHERE t.room_id = :roomId AND t.role = 'INTERVIEWEE' AND t.status <> 'CANCELED' AND m.status <> 'WITHDRAWN'
            ORDER BY t.id
            """,
        nativeQuery = true,
    )
    fun findTargets(
        roomId: Long,
        interviewerReservationId: Long,
    ): List<EvaluationTarget>
}
