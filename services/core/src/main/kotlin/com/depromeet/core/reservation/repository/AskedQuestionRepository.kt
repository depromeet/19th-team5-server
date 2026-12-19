package com.depromeet.core.reservation.repository

import com.depromeet.core.reservation.domain.AskedQuestion
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import java.time.Instant
import java.util.UUID

/** `request_id` 멱등성 조회 결과. `reservation` 조인으로 방 ID와 두 회원 ID를 함께 읽는다 */
interface AskedQuestionRecord {
    val id: Long
    val roomId: Long
    val interviewerMemberId: Long
    val targetMemberId: Long
    val text: String
    val askedAt: Instant
}

/** 예약 하나가 면접 중 주고받은 실시간 질문 수 */
interface AskedQuestionCount {
    val reservationId: Long
    val count: Long
}

interface AskedQuestionRepository : JpaRepository<AskedQuestion, Long> {
    /**
     * 실시간 질문을 넣는다. 같은 `request_id`가 이미 있으면 아무것도 하지 않고 null을 준다.
     * 동시 재시도에서도 유니크 제약이 한 행만 남기므로 방 행을 잠그지 않는다.
     */
    @Query(
        value =
            """
            INSERT INTO asked_question (
                interviewer_reservation_id,
                interviewee_reservation_id,
                text,
                asked_at,
                request_id,
                created_at
            )
            VALUES (:interviewerReservationId, :intervieweeReservationId, :text, :askedAt, :requestId, :now)
            ON CONFLICT (request_id) DO NOTHING
            RETURNING id
            """,
        nativeQuery = true,
    )
    fun insertIfAbsent(
        interviewerReservationId: Long,
        intervieweeReservationId: Long,
        text: String,
        askedAt: Instant,
        requestId: UUID,
        now: Instant,
    ): Long?

    /** `request_id`로 기존 질문을 예약과 함께 읽는다. 멱등성 재시도 응답에 쓴다 */
    @Query(
        value =
            """
            SELECT q.id AS id,
                   ir.room_id AS roomId,
                   ir.member_id AS interviewerMemberId,
                   ie.member_id AS targetMemberId,
                   q.text AS text,
                   q.asked_at AS askedAt
            FROM asked_question q
            JOIN reservation ir ON ir.id = q.interviewer_reservation_id
            JOIN reservation ie ON ie.id = q.interviewee_reservation_id
            WHERE q.request_id = :requestId
            """,
        nativeQuery = true,
    )
    fun findByRequestIdWithMembers(requestId: UUID): AskedQuestionRecord?

    /** 면접자가 결과 봉투에서 볼 실시간 질문 목록. 출제 시각 순, 같은 시각이면 ID 순 */
    fun findAllByIntervieweeReservationIdOrderByAskedAtAscIdAsc(intervieweeReservationId: Long): List<AskedQuestion>

    /** 예약마다 받았거나 낸 실시간 질문 수. 예약 ID는 한 역할에만 속하므로 면접자·면접관 어느 쪽 열이든 센다 */
    @Query(
        value =
            """
            SELECT t.reservation_id AS reservationId, COUNT(*) AS count
            FROM (
                SELECT interviewee_reservation_id AS reservation_id FROM asked_question WHERE interviewee_reservation_id IN (:ids)
                UNION ALL
                SELECT interviewer_reservation_id AS reservation_id FROM asked_question WHERE interviewer_reservation_id IN (:ids)
            ) t
            GROUP BY t.reservation_id
            """,
        nativeQuery = true,
    )
    fun countByReservations(ids: Collection<Long>): List<AskedQuestionCount>
}
