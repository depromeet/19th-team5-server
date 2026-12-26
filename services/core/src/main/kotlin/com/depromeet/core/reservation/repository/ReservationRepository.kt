package com.depromeet.core.reservation.repository

import com.depromeet.core.member.domain.Member
import com.depromeet.core.reservation.domain.InterviewRoom
import com.depromeet.core.reservation.domain.IntervieweeProfile
import com.depromeet.core.reservation.domain.Reservation
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.ReservationStatus
import com.depromeet.core.reservation.domain.RoomParticipant
import com.depromeet.core.reservation.domain.RoomReservationFact
import jakarta.persistence.LockModeType
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant

/** 한 방에 있는 내 예약 */
interface MyReservationId {
    val roomId: Long
    val id: Long
}

/** 회원·역할별 면접 횟수 */
interface MemberInterviewCount {
    val memberId: Long
    val role: ReservationRole
    val count: Long
}

/** 한 쿼리로 읽은 예약과 그 방. 예약 상태와 방 취소가 같은 시점의 값이다 */
data class ReservationWithRoom(
    val reservation: Reservation,
    val room: InterviewRoom,
)

/** 한 쿼리로 읽은 예약과 그 회원 */
data class ReservationWithMember(
    val reservation: Reservation,
    val member: Member,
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

    /** 운영자가 보는 방 참가자. 취소된 예약도 주고 탈퇴한 회원은 뺀다 (예약 ID 순) */
    @Query(
        """
        select new com.depromeet.core.reservation.repository.ReservationWithMember(v, m)
        from Reservation v, Member m
        where v.roomId in :roomIds and m.id = v.memberId
          and m.status <> com.depromeet.core.member.domain.MemberStatus.WITHDRAWN
        order by v.id
        """,
    )
    fun findAllWithMember(roomIds: Collection<Long>): List<ReservationWithMember>

    /** 운영자가 보는 회원의 예약 이력. 시작 시각(자유방은 만든 시각) 최신순이고 `(시각, 예약 ID)`가 커서보다 작은 것만 준다 */
    @Query(
        """
        select new com.depromeet.core.reservation.repository.ReservationWithRoom(v, r)
        from Reservation v, InterviewRoom r
        where r.id = v.roomId and v.memberId = :memberId
          and (coalesce(r.startsAt, r.opensAt) < :before or (coalesce(r.startsAt, r.opensAt) = :before and v.id < :beforeId))
        order by coalesce(r.startsAt, r.opensAt) desc, v.id desc
        """,
    )
    fun findHistory(
        memberId: Long,
        before: Instant,
        beforeId: Long,
        pageable: Pageable,
    ): List<ReservationWithRoom>

    /** 면접권 잔액. 내역의 합이다 (ADR-0063) */
    @Query(
        value =
            """
            SELECT COALESCE(sum(amount), 0) FROM ticket_transaction WHERE member_id = :memberId
            """,
        nativeQuery = true,
    )
    fun ticketBalance(memberId: Long): Long

    /** 면접권 내역 한 줄. 환불과 보상은 예약을 바꾸는 쿼리가 함께 넣으므로 여기로 오지 않는다 */
    @Modifying
    @Query(
        value =
            "INSERT INTO ticket_transaction (member_id, type, amount, reservation_id, created_at) " +
                "VALUES (:memberId, :type, :amount, :reservationId, :now)",
        nativeQuery = true,
    )
    fun addTicketTransaction(
        memberId: Long,
        type: String,
        amount: Int,
        reservationId: Long?,
        now: Instant,
    ): Int

    /**
     * 시작 시각이 (from, to) 안에 있는 방에 이 회원의 취소되지 않은 예약이 있는지. 방이 쓰는 구간은 모두 50분(대기실 20분 + 면접 30분)이라
     * 시작 시각 차이가 50분보다 작으면 겹친다. 끝 시각 정각에 시작하는 방은 겹치지 않는다. 같은 방은 차이가 0이라 같은 쿼리가 잡는다.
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

    /** 취소되지도 끝나지도 않은 자유방에 이 회원의 취소되지 않은 예약이 있는지. [startedAfter] 이전에 시작한 방은 끝났다 (RSV-09) */
    @Query(
        """
        select count(v) > 0 from Reservation v, InterviewRoom r
        where r.id = v.roomId and v.memberId = :memberId
          and v.status <> com.depromeet.core.reservation.domain.ReservationStatus.CANCELED
          and r.startsAt is null and r.canceledAt is null and r.finishedAt is null
          and (r.startedAt is null or r.startedAt > :startedAfter)
        """,
    )
    fun existsUnfinishedOnDemand(
        memberId: Long,
        startedAfter: Instant,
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

    /**
     * 이 방에서 내 취소되지 않은 예약을 잠그고 읽는다. 평가표 제출은 이 행에서 줄을 선다 (ADR-0040).
     * 취소되지 않은 예약은 방마다 하나뿐이다 (`uk_reservation_room_member`).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query(
        """
        select v from Reservation v
        where v.roomId = :roomId and v.memberId = :memberId
          and v.status <> com.depromeet.core.reservation.domain.ReservationStatus.CANCELED
        """,
    )
    fun findActiveForUpdate(
        roomId: Long,
        memberId: Long,
    ): Reservation?

    /** 이 방에서 내 취소되지 않은 예약. 잠그지 않고 읽는다 */
    @Query(
        """
        select v from Reservation v
        where v.roomId = :roomId and v.memberId = :memberId
          and v.status <> com.depromeet.core.reservation.domain.ReservationStatus.CANCELED
        """,
    )
    fun findActiveReservation(
        roomId: Long,
        memberId: Long,
    ): Reservation?

    /** 권한 판단에 넘기는 방 참가 사실. 취소된 예약도 상태와 함께 준다 (참가 중인지는 권한 판단이 정한다) */
    @Query(
        """
        select new com.depromeet.core.reservation.domain.RoomReservationFact(
            v.roomId, v.memberId, v.role, v.status, m.status, v.droppedOutAt
        )
        from Reservation v, Member m
        where v.roomId = :roomId and m.id = v.memberId
        """,
    )
    fun findRoomFacts(roomId: Long): List<RoomReservationFact>

    /** 이 방의 면접자: 취소·노쇼가 아니고 탈퇴하지 않은 면접자 예약 전부 (예약 ID 순). 탈퇴한 회원은 빠진다 (ACC-13) */
    @Query(
        """
        select new com.depromeet.core.reservation.domain.IntervieweeProfile(v.id, v.memberId, m.nickname, m.avatarId, m.careerLevel)
        from Reservation v, Member m
        where v.roomId = :roomId and m.id = v.memberId
          and v.role = com.depromeet.core.reservation.domain.ReservationRole.INTERVIEWEE
          and v.status <> com.depromeet.core.reservation.domain.ReservationStatus.CANCELED
          and v.status <> com.depromeet.core.reservation.domain.ReservationStatus.NO_SHOW
          and m.status <> com.depromeet.core.member.domain.MemberStatus.WITHDRAWN
        order by v.id
        """,
    )
    fun findIntervieweeProfiles(roomId: Long): List<IntervieweeProfile>

    /** realtime에 줄 참가자: 취소되지 않았고 탈퇴하지 않은 회원의 예약 전부 (예약 ID 순). 탈퇴한 회원은 빠진다 (ADR-0038) */
    @Query(
        """
        select new com.depromeet.core.reservation.domain.RoomParticipant(v.id, v.memberId, m.nickname, m.avatarId, m.careerLevel, v.role)
        from Reservation v, Member m
        where v.roomId = :roomId and m.id = v.memberId
          and v.status <> com.depromeet.core.reservation.domain.ReservationStatus.CANCELED
          and m.status <> com.depromeet.core.member.domain.MemberStatus.WITHDRAWN
        order by v.id
        """,
    )
    fun findParticipants(roomId: Long): List<RoomParticipant>

    /**
     * 면접관 보상 지급. 아직 받지 않은 예약만 바뀐다. 1이면 지금 지급한 것이고 0이면 이미 받았다.
     * 바뀐 예약에만 `REWARD` 내역을 같은 문장으로 넣는다 (ADR-0063).
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        value =
            """
            WITH rewarded AS (
                UPDATE reservation SET rewarded_at = :now, updated_at = :now WHERE id = :id AND rewarded_at IS NULL
                RETURNING id, member_id
            )
            INSERT INTO ticket_transaction (member_id, type, amount, reservation_id, created_at)
            SELECT member_id, 'REWARD', 1, id, :now FROM rewarded
            """,
        nativeQuery = true,
    )
    fun grantReward(
        id: Long,
        now: Instant,
    ): Int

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
     * 바뀐 예약이 면접자면 `REFUND` 내역을 같은 문장으로 넣는다 (ADR-0063).
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        value =
            """
            WITH canceled AS (
                UPDATE reservation SET status = 'CANCELED', cancel_reason = 'MEMBER', updated_at = :now
                WHERE id = :id AND status = 'RESERVED'
                RETURNING id, member_id, role
            )
            INSERT INTO ticket_transaction (member_id, type, amount, reservation_id, created_at)
            SELECT member_id, 'REFUND', 1, id, :now FROM canceled WHERE role = 'INTERVIEWEE'
            """,
        nativeQuery = true,
    )
    fun cancelByMember(
        id: Long,
        now: Instant,
    )

    /**
     * 방 취소. 그 방의 `RESERVED` 예약을 모두 취소한다. 면접자·면접관 모두이고 탈퇴한 회원의 예약도 같다.
     * 운영자 방 취소 트랜잭션이 방 행을 잠근 채 부른다. 면접자마다 `REFUND` 내역을 같은 문장으로 넣는다 (ADR-0063).
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        value =
            """
            WITH canceled AS (
                UPDATE reservation SET status = 'CANCELED', cancel_reason = 'ROOM_CANCELED', updated_at = :now
                WHERE room_id = :roomId AND status = 'RESERVED'
                RETURNING id, member_id, role
            )
            INSERT INTO ticket_transaction (member_id, type, amount, reservation_id, created_at)
            SELECT member_id, 'REFUND', 1, id, :now FROM canceled WHERE role = 'INTERVIEWEE'
            """,
        nativeQuery = true,
    )
    fun cancelAllOfRoom(
        roomId: Long,
        now: Instant,
    )

    /** 자유방의 본인 취소. 출석한 예약도 취소하고, 면접권을 쓰지 않았으므로 환불 내역이 없다. 방 행을 잠근 채 부른다 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        """
        update Reservation v
        set v.status = com.depromeet.core.reservation.domain.ReservationStatus.CANCELED,
            v.cancelReason = com.depromeet.core.reservation.domain.ReservationCancelReason.MEMBER, v.updatedAt = :now
        where v.id = :id and v.status <> com.depromeet.core.reservation.domain.ReservationStatus.CANCELED
        """,
    )
    fun cancelOnDemandByMember(
        id: Long,
        now: Instant,
    ): Int

    /** 자유방의 방 취소. 나머지는 [cancelOnDemandByMember]와 같다 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        """
        update Reservation v
        set v.status = com.depromeet.core.reservation.domain.ReservationStatus.CANCELED,
            v.cancelReason = com.depromeet.core.reservation.domain.ReservationCancelReason.ROOM_CANCELED, v.updatedAt = :now
        where v.roomId = :roomId and v.status <> com.depromeet.core.reservation.domain.ReservationStatus.CANCELED
        """,
    )
    fun cancelAllOfOnDemandRoom(
        roomId: Long,
        now: Instant,
    ): Int

    /** 그 방의 취소되지 않은 예약자 회원 ID (ID 순). 노쇼 확정이 방 행보다 먼저 이 순서로 회원 행을 잠근다 */
    @Query(
        """
        select v.memberId from Reservation v
        where v.roomId = :roomId
          and v.status <> com.depromeet.core.reservation.domain.ReservationStatus.CANCELED
        order by v.memberId
        """,
    )
    fun findMemberIds(roomId: Long): List<Long>

    /** 출석 기록. `RESERVED`인 예약만 바뀐다. 방 행을 잠근 채 부른다 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        """
        update Reservation v
        set v.status = com.depromeet.core.reservation.domain.ReservationStatus.ATTENDED,
            v.attendedAt = :attendTime, v.updatedAt = :now
        where v.id = :id and v.status = com.depromeet.core.reservation.domain.ReservationStatus.RESERVED
        """,
    )
    fun markAttended(
        id: Long,
        attendTime: Instant,
        now: Instant,
    ): Int

    /** 대기실에 들어오지 않은 예약을 노쇼로 확정하고 그 회원 ID를 준다. 방 행을 잠근 채 부른다 */
    @Query(
        value =
            """
            UPDATE reservation SET status = 'NO_SHOW', updated_at = :now
            WHERE room_id = :roomId AND status = 'RESERVED'
            RETURNING member_id
            """,
        nativeQuery = true,
    )
    fun markNoShows(
        roomId: Long,
        now: Instant,
    ): List<Long>

    /** 이 방에 출석한 탈퇴하지 않은 회원 수. 그 뒤 중도 이탈했어도 센다 */
    @Query(
        value =
            """
            SELECT count(*)
            FROM reservation v JOIN member m ON m.id = v.member_id
            WHERE v.room_id = :roomId AND v.role = :role AND v.attended_at IS NOT NULL AND m.status <> 'WITHDRAWN'
            """,
        nativeQuery = true,
    )
    fun countAttended(
        roomId: Long,
        role: String,
    ): Long

    /**
     * 중도 이탈로 확정할 내 예약. 방이 취소돼 환불된 예약도 출석했었다면 대상이다. realtime은 이탈 보고와 방 취소 통지를
     * 따로 보내 취소가 먼저 올 수 있다 (docs/design/reservation.md 「면접 수명 주기」).
     */
    @Query(
        value =
            """
            SELECT * FROM reservation
            WHERE room_id = :roomId AND member_id = :memberId
              AND (status <> 'CANCELED' OR (cancel_reason = 'ROOM_CANCELED' AND attended_at IS NOT NULL))
            ORDER BY id DESC LIMIT 1
            """,
        nativeQuery = true,
    )
    fun findForDropout(
        roomId: Long,
        memberId: Long,
    ): Reservation?

    /** 중도 이탈. 노쇼와 같이 처리하되 [Reservation.droppedOutAt]으로 구분한다 (INT-11) */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        """
        update Reservation v
        set v.status = com.depromeet.core.reservation.domain.ReservationStatus.NO_SHOW,
            v.cancelReason = null, v.droppedOutAt = :dropoutTime, v.updatedAt = :now
        where v.id = :id
        """,
    )
    fun markDroppedOut(
        id: Long,
        dropoutTime: Instant,
        now: Instant,
    ): Int

    /** 면접 중 방 취소. 출석한 예약만 취소하고 면접자마다 `REFUND` 내역을 같은 문장으로 넣는다. 미출석자와 이탈자는 남는다 (TKT-02). 방 행을 잠근 채 부른다 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        value =
            """
            WITH canceled AS (
                UPDATE reservation SET status = 'CANCELED', cancel_reason = 'ROOM_CANCELED', updated_at = :now
                WHERE room_id = :roomId AND status = 'ATTENDED'
                RETURNING id, member_id, role
            )
            INSERT INTO ticket_transaction (member_id, type, amount, reservation_id, created_at)
            SELECT member_id, 'REFUND', 1, id, :now FROM canceled WHERE role = 'INTERVIEWEE'
            """,
        nativeQuery = true,
    )
    fun cancelAttendedOfRoom(
        roomId: Long,
        now: Instant,
    )

    /**
     * 면접자·면접관 참여 횟수 (정책 MEM-08). [statuses] 상태이고 시작 시각이 [startedBefore] 이하인(끝난) 방의 예약을
     * 회원과 역할별로 센다. 시작 시각이 없는 자유방은 빠진다. 기록이 없는 회원·역할은 결과에 없다.
     */
    @Query(
        """
        select v.memberId as memberId, v.role as role, count(v) as count
        from Reservation v, InterviewRoom r
        where r.id = v.roomId and v.memberId in :memberIds and v.status in :statuses and r.startsAt <= :startedBefore
        group by v.memberId, v.role
        """,
    )
    fun countEndedInterviews(
        memberIds: Collection<Long>,
        statuses: Collection<ReservationStatus>,
        startedBefore: Instant,
    ): List<MemberInterviewCount>
}
