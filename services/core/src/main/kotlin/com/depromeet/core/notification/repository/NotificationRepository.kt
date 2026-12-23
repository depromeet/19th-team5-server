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
    @Modifying
    @Query(
        value =
            """
            INSERT INTO notification (member_id, type, room_id, reservation_id, cancel_reason, created_at)
            SELECT r.member_id, 'ROOM_CANCELED', r.room_id, r.id, :reason, :now
            FROM reservation r JOIN member m ON m.id = r.member_id
            WHERE r.room_id = :roomId AND r.cancel_reason IS DISTINCT FROM 'MEMBER' AND m.status <> 'WITHDRAWN'
            FOR KEY SHARE OF m
            ON CONFLICT (member_id, type, room_id) DO NOTHING
            """,
        nativeQuery = true,
    )
    fun insertRoomCanceled(
        roomId: Long,
        reason: String,
        now: Instant,
    ): Int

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
