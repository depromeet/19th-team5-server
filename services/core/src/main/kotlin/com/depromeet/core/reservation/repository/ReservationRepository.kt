package com.depromeet.core.reservation.repository

import com.depromeet.core.reservation.domain.InterviewRoom
import com.depromeet.core.reservation.domain.Reservation
import com.depromeet.core.reservation.domain.ReservationStatus
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant

/** 한 방에 있는 내 예약 */
interface MyReservationId {
    val roomId: Long
    val id: Long
}

/** 한 쿼리로 읽은 예약과 그 방. 예약 상태와 방 취소가 같은 시점의 값이다 */
data class ReservationWithRoom(
    val reservation: Reservation,
    val room: InterviewRoom,
)

interface ReservationRepository : JpaRepository<Reservation, Long> {
    /** 남의 예약과 없는 예약을 구분하지 않으려고 주인 조건을 함께 건다 */
    fun findByIdAndMemberId(
        id: Long,
        memberId: Long,
    ): Reservation?

    /**
     * 내 예약과 그 방을 한 쿼리로 읽는다. 예약과 방을 따로 읽으면 READ COMMITTED에서 그 사이 운영자의 방 취소가 커밋돼
     * `RESERVED`인 예약에 `CANCELED` 방이 붙을 수 있다. 정렬은 호출하는 쪽이 한다.
     */
    @Query(
        """
        select new com.depromeet.core.reservation.repository.ReservationWithRoom(v, r)
        from Reservation v, InterviewRoom r
        where r.id = v.roomId and v.memberId = :memberId and v.status in :statuses
        """,
    )
    fun findAllWithRoom(
        memberId: Long,
        statuses: Collection<ReservationStatus>,
    ): List<ReservationWithRoom>

    /** 남의 예약과 없는 예약을 구분하지 않으려고 주인 조건을 함께 건다. 예약과 방을 한 쿼리로 읽는다 */
    @Query(
        """
        select new com.depromeet.core.reservation.repository.ReservationWithRoom(v, r)
        from Reservation v, InterviewRoom r
        where r.id = v.roomId and v.id = :id and v.memberId = :memberId
        """,
    )
    fun findWithRoom(
        id: Long,
        memberId: Long,
    ): ReservationWithRoom?

    /**
     * 면접권 잔액 (ADR-0037). 가입한 모든 회원이 2장에서 시작하고, 취소되지 않은 면접자 예약마다 1장을 쓰고,
     * 보상 시각이 있는 면접관 예약마다 1장을 받는다. `ATTENDED`·`NO_SHOW`도 쓴 것으로 센다.
     */
    @Query(
        value =
            """
            SELECT 2
                 - count(*) FILTER (WHERE role = 'INTERVIEWEE' AND status <> 'CANCELED')
                 + count(*) FILTER (WHERE rewarded_at IS NOT NULL)
            FROM reservation
            WHERE member_id = :memberId
            """,
        nativeQuery = true,
    )
    fun ticketBalance(memberId: Long): Long

    /**
     * 시작 시각이 (from, to) 안에 있는 방에 이 회원의 취소되지 않은 예약이 있는지. 면접은 모두 30분이라
     * 시작 시각 차이가 30분보다 작으면 겹친다. 같은 방은 차이가 0이라 같은 쿼리가 잡는다.
     */
    @Query(
        value =
            """
            SELECT EXISTS (
                SELECT 1 FROM reservation v JOIN interview_room r ON r.id = v.room_id
                WHERE v.member_id = :memberId AND v.status <> 'CANCELED'
                  AND r.starts_at > :from AND r.starts_at < :to
            )
            """,
        nativeQuery = true,
    )
    fun existsOverlapping(
        memberId: Long,
        from: Instant,
        to: Instant,
    ): Boolean

    /**
     * 이 방·이 역할의 자리를 차지한 예약 수. 탈퇴한 회원의 예약은 세지 않는다 (ACC-13, ADR-0038).
     * 방 행을 잠근 뒤에 부른다. READ COMMITTED라 문장마다 그 시점에 커밋된 행을 센다.
     */
    @Query(
        value =
            """
            SELECT count(*)
            FROM reservation v JOIN member m ON m.id = v.member_id
            WHERE v.room_id = :roomId AND v.role = :role AND v.status <> 'CANCELED' AND m.status <> 'WITHDRAWN'
            """,
        nativeQuery = true,
    )
    fun countTaken(
        roomId: Long,
        role: String,
    ): Long

    /** 방 목록·상세의 `myReservationId`. 취소되지 않은 예약은 방마다 하나뿐이다 (`uk_reservation_room_member`) */
    @Query(
        """
        select v.roomId as roomId, v.id as id from Reservation v
        where v.memberId = :memberId and v.roomId in :roomIds
          and v.status <> com.depromeet.core.reservation.domain.ReservationStatus.CANCELED
        """,
    )
    fun findMyReservationIds(
        memberId: Long,
        roomIds: Collection<Long>,
    ): List<MyReservationId>

    /**
     * 본인 취소. `RESERVED`인 예약만 바뀐다. 0행이면 그 사이 취소됐다(운영자 방 취소 포함).
     * 회원 행도 방 행도 잠그지 않는다 (ADR-0036). 취소는 자리와 면접권을 늘리기만 한다.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        """
        update Reservation v
        set v.status = com.depromeet.core.reservation.domain.ReservationStatus.CANCELED,
            v.cancelReason = com.depromeet.core.reservation.domain.ReservationCancelReason.MEMBER,
            v.updatedAt = :now
        where v.id = :id and v.status = com.depromeet.core.reservation.domain.ReservationStatus.RESERVED
        """,
    )
    fun cancelByMember(
        id: Long,
        now: Instant,
    ): Int

    /**
     * 방 취소. 그 방의 `RESERVED` 예약을 모두 취소한다. 면접자·면접관 모두이고 탈퇴한 회원의 예약도 같다.
     * 운영자 방 취소 트랜잭션이 방 행을 잠근 채 부른다. 회원 행은 건드리지 않는다 (ADR-0037).
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        """
        update Reservation v
        set v.status = com.depromeet.core.reservation.domain.ReservationStatus.CANCELED,
            v.cancelReason = com.depromeet.core.reservation.domain.ReservationCancelReason.ROOM_CANCELED,
            v.updatedAt = :now
        where v.roomId = :roomId and v.status = com.depromeet.core.reservation.domain.ReservationStatus.RESERVED
        """,
    )
    fun cancelAllOfRoom(
        roomId: Long,
        now: Instant,
    ): Int
}
