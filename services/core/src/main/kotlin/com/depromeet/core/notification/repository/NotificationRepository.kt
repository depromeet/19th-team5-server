package com.depromeet.core.notification.repository

import com.depromeet.core.notification.domain.Notification
import com.depromeet.core.reservation.domain.InterviewRoom
import com.depromeet.core.reservation.domain.Reservation
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant

interface NotificationWithRoom {
    val notification: Notification
    val room: InterviewRoom
    val reservation: Reservation
}

interface ResultCandidate {
    val reservationId: Long
    val roomId: Long
    val startsAt: Instant
}

// insert 쿼리는 새로 만든 알림의 회원 ID를 돌려준다. 결과를 받아야 해서 @Modifying을 붙이지 않는다
interface NotificationRepository : JpaRepository<Notification, Long> {
    @Query(
        """
        select n as notification, r as room, v as reservation
        from Notification n
            join InterviewRoom r on r.id = n.roomId
            join Reservation v on v.id = n.reservationId
        where n.memberId = :memberId and n.createdAt > :cutoff
        order by n.createdAt desc, n.id desc
        """,
    )
    fun findRecent(
        memberId: Long,
        cutoff: Instant,
    ): List<NotificationWithRoom>

    /**
     * 본인이 취소한 예약과 탈퇴 회원을 뺀 그 방의 예약마다 방 취소 알림을 만든다. 만든 행 수를 준다.
     * 탈퇴가 이메일을 지운 뒤라면 `FOR KEY SHARE`가 기다렸다가 상태를 다시 본다. 그 전에 만든 행은 탈퇴의 알림 삭제가 지운다
     */
    @Query(
        value =
            """
            INSERT INTO notification (member_id, type, room_id, reservation_id, cancel_reason, created_at)
            SELECT r.member_id, 'ROOM_CANCELED', r.room_id, r.id, :reason, :now
            FROM reservation r JOIN member m ON m.id = r.member_id
            WHERE r.room_id = :roomId AND r.cancel_reason IS DISTINCT FROM 'MEMBER' AND m.status <> 'WITHDRAWN'
            FOR KEY SHARE OF m
            ON CONFLICT (member_id, type, room_id) DO NOTHING
            RETURNING member_id
            """,
        nativeQuery = true,
    )
    fun insertRoomCanceled(
        roomId: Long,
        reason: String,
        now: Instant,
    ): List<Long>

    /*
     * 시간 알림 (docs/design/notification.md). 시작 시각이 (startsAfter, startsUntil]인 방의 예약에 만든다.
     * 방에 FOR SHARE를 거는 이유: 취소는 키가 아닌 canceled_at을 바꿔 FOR KEY SHARE는 기다리지 않는다
     */
    @Query(
        value =
            """
            INSERT INTO notification (member_id, type, room_id, reservation_id, created_at)
            SELECT r.member_id, 'RESERVATION_LOCKED', r.room_id, r.id, :now
            FROM reservation r JOIN member m ON m.id = r.member_id JOIN interview_room i ON i.id = r.room_id
            WHERE i.canceled_at IS NULL AND i.starts_at > :startsAfter AND i.starts_at <= :startsUntil
              AND r.status IN ('RESERVED', 'ATTENDED') AND m.status <> 'WITHDRAWN' AND i.capacity_checked_at IS NOT NULL
            FOR KEY SHARE OF m FOR SHARE OF i
            ON CONFLICT (member_id, type, room_id) DO NOTHING
            RETURNING member_id
            """,
        nativeQuery = true,
    )
    fun insertReservationLocked(
        now: Instant,
        startsAfter: Instant,
        startsUntil: Instant,
    ): List<Long>

    @Query(
        value =
            """
            INSERT INTO notification (member_id, type, room_id, reservation_id, created_at)
            SELECT r.member_id, 'WAITING_ROOM_SOON', r.room_id, r.id, :now
            FROM reservation r JOIN member m ON m.id = r.member_id JOIN interview_room i ON i.id = r.room_id
            WHERE i.canceled_at IS NULL AND i.capacity_checked_at IS NOT NULL AND i.starts_at > :startsAfter AND i.starts_at <= :startsUntil
              AND r.status IN ('RESERVED', 'ATTENDED') AND m.status <> 'WITHDRAWN'
            FOR KEY SHARE OF m FOR SHARE OF i
            ON CONFLICT (member_id, type, room_id) DO NOTHING
            RETURNING member_id
            """,
        nativeQuery = true,
    )
    fun insertWaitingRoomSoon(
        now: Instant,
        startsAfter: Instant,
        startsUntil: Instant,
    ): List<Long>

    @Query(
        value =
            """
            INSERT INTO notification (member_id, type, room_id, reservation_id, created_at)
            SELECT r.member_id, 'DOCUMENTS_ARRIVED', r.room_id, r.id, :now
            FROM reservation r JOIN member m ON m.id = r.member_id JOIN interview_room i ON i.id = r.room_id
            WHERE i.canceled_at IS NULL AND i.capacity_checked_at IS NOT NULL AND i.starts_at > :startsAfter AND i.starts_at <= :startsUntil
              AND r.status IN ('RESERVED', 'ATTENDED') AND m.status <> 'WITHDRAWN' AND r.role = 'INTERVIEWER'
            FOR KEY SHARE OF m FOR SHARE OF i FOR SHARE OF r
            ON CONFLICT (member_id, type, room_id) DO NOTHING
            RETURNING member_id
            """,
        nativeQuery = true,
    )
    fun insertDocumentsArrived(
        now: Instant,
        startsAfter: Instant,
        startsUntil: Instant,
    ): List<Long>

    /** 시작 시각이 (startsAfter, now]인 방에서 결과 도착 알림이 아직 없는 면접자 예약. 열렸는지는 서비스가 판정한다 */
    @Query(
        """
        select v.id as reservationId, v.roomId as roomId, r.startsAt as startsAt
        from Reservation v
            join InterviewRoom r on r.id = v.roomId
            join Member m on m.id = v.memberId
        where r.canceledAt is null and r.startsAt > :startsAfter and r.startsAt <= :now
          and v.role = com.depromeet.core.reservation.domain.ReservationRole.INTERVIEWEE
          and v.status in (
              com.depromeet.core.reservation.domain.ReservationStatus.RESERVED,
              com.depromeet.core.reservation.domain.ReservationStatus.ATTENDED)
          and m.status <> com.depromeet.core.member.domain.MemberStatus.WITHDRAWN
          and not exists (
              select 1 from Notification n
              where n.memberId = v.memberId and n.roomId = v.roomId
                and n.type = com.depromeet.core.notification.domain.NotificationType.RESULT_ARRIVED)
        order by v.roomId, v.id
        """,
    )
    fun findResultCandidates(
        startsAfter: Instant,
        now: Instant,
    ): List<ResultCandidate>

    /*
     * 판정한 뒤 취소·노쇼·탈퇴가 됐을 수 있어 다시 확인하며 넣는다.
     * 예약에도 FOR SHARE를 거는 이유: 이탈은 방을 바꾸지 않고 예약만 노쇼로 바꿔, 방 잠금을 기다린 뒤에도 옛 예약 상태가 보인다.
     * 잠금 순서(회원, 방, 예약)는 이탈 처리와 같다
     */
    @Query(
        value =
            """
            INSERT INTO notification (member_id, type, room_id, reservation_id, created_at)
            SELECT r.member_id, 'RESULT_ARRIVED', r.room_id, r.id, :now
            FROM reservation r JOIN member m ON m.id = r.member_id JOIN interview_room i ON i.id = r.room_id
            WHERE r.id = :reservationId AND r.role = 'INTERVIEWEE' AND r.status IN ('RESERVED', 'ATTENDED')
              AND m.status <> 'WITHDRAWN' AND i.canceled_at IS NULL
            FOR KEY SHARE OF m FOR SHARE OF i FOR SHARE OF r
            ON CONFLICT (member_id, type, room_id) DO NOTHING
            RETURNING member_id
            """,
        nativeQuery = true,
    )
    fun insertResultArrived(
        reservationId: Long,
        now: Instant,
    ): List<Long>

    /** 목록은 `createdAt > cutoff`만 보므로 보이는 알림은 지워지지 않는다 */
    @Modifying
    @Query("delete from Notification n where n.createdAt <= :cutoff")
    fun deleteCreatedAtOrBefore(cutoff: Instant): Int

    @Modifying
    @Query("delete from Notification n where n.memberId = :memberId")
    fun deleteAllByMember(memberId: Long): Int

    /** 처음 읽은 시각을 둔다. 내 알림이 아니거나 보관 기간이 지났으면 0 */
    @Modifying
    @Query(
        """
        update Notification n set n.readAt = coalesce(n.readAt, :now)
        where n.id = :id and n.memberId = :memberId and n.createdAt > :cutoff
        """,
    )
    fun markRead(
        id: Long,
        memberId: Long,
        now: Instant,
        cutoff: Instant,
    ): Int
}
