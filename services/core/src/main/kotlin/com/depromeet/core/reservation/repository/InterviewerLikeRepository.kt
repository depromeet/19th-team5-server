package com.depromeet.core.reservation.repository

import com.depromeet.core.reservation.domain.InterviewerLike
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant

interface InterviewerLikeRepository : JpaRepository<InterviewerLike, Long> {
    /**
     * 좋아요를 보낸다. 이미 보냈으면 아무것도 하지 않는다.
     * 같은 요청이 겹쳐도 유니크 제약이 한 행만 남기므로 잠그지 않는다 (docs/design/like.md 「보내기」).
     */
    @Modifying
    @Query(
        value =
            """
            INSERT INTO interviewer_like (interviewee_reservation_id, interviewer_reservation_id, created_at)
            VALUES (:intervieweeReservationId, :interviewerReservationId, :now)
            ON CONFLICT (interviewee_reservation_id, interviewer_reservation_id) DO NOTHING
            """,
        nativeQuery = true,
    )
    fun give(
        intervieweeReservationId: Long,
        interviewerReservationId: Long,
        now: Instant,
    ): Int

    /** 좋아요를 거둔다. 없어도 오류가 아니다 */
    @Modifying
    @Query(
        "delete from InterviewerLike l where l.intervieweeReservationId = :intervieweeReservationId " +
            "and l.interviewerReservationId = :interviewerReservationId",
    )
    fun withdraw(
        intervieweeReservationId: Long,
        interviewerReservationId: Long,
    ): Int

    /** 이 면접자 예약이 좋아요를 보낸 면접관 예약 ID. 결과 봉투의 `liked`를 채운다 */
    @Query("select l.interviewerReservationId from InterviewerLike l where l.intervieweeReservationId = :intervieweeReservationId")
    fun findGivenInterviewerIds(intervieweeReservationId: Long): List<Long>

    /**
     * 면접관 회원이 받은 좋아요 수. 방이 달라도 합치고, 자유방에서 받은 것과 탈퇴한 면접자가 보낸 좋아요는 세지 않는다.
     * 수를 저장하는 컬럼은 없다
     */
    @Query(
        value =
            """
            SELECT count(*)
            FROM interviewer_like l
            JOIN reservation r ON r.id = l.interviewer_reservation_id
            JOIN reservation t ON t.id = l.interviewee_reservation_id
            JOIN member m ON m.id = t.member_id
            JOIN interview_room i ON i.id = r.room_id
            WHERE r.member_id = :memberId AND m.status <> 'WITHDRAWN' AND i.schedule_type = 'REGULAR'
            """,
        nativeQuery = true,
    )
    fun countReceived(memberId: Long): Long
}
