package com.depromeet.core.reservation.repository

import com.depromeet.core.reservation.domain.InterviewRoom
import jakarta.persistence.LockModeType
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import java.time.Instant

/** 방 하나의 역할별 자리를 차지한 예약 수 */
interface SeatCount {
    val roomId: Long
    val role: String
    val taken: Long
}

interface InterviewRoomRepository : JpaRepository<InterviewRoom, Long> {
    /**
     * 목록에 보이는 방: 하루 범위 안, 공개됨, 취소 안 됨. 예약 마감(시작 1시간 전)이 지난 방과 정원이 찬 방도 준다(RSV-06).
     * 남은 자리는 [seatCounts]로 세고, 예약할 수 있는지는 호출하는 쪽이 `status`와 남은 자리로 정한다.
     * `idx_interview_room_starts_at`을 탄다.
     */
    @Query(
        """
        select r from InterviewRoom r
        where r.startsAt >= :from and r.startsAt < :to
          and r.opensAt <= :now and r.canceledAt is null
        order by r.startsAt, r.id
        """,
    )
    fun findListed(
        from: Instant,
        to: Instant,
        now: Instant,
    ): List<InterviewRoom>

    /** 취소되지 않았고 조기 종료하지 않은 자유방 (만든 순). 시간이 다 돼 끝난 방은 호출하는 쪽이 상태로 거른다 */
    @Query("select r from InterviewRoom r where r.startsAt is null and r.canceledAt is null and r.finishedAt is null order by r.id")
    fun findOnDemandCandidates(): List<InterviewRoom>

    /** 운영자 목록: 하루 범위 안의 방 전부. 공개 전 방과 취소된 방도 준다. 자유방은 만든 날에 넣는다 */
    @Query(
        """
        select r from InterviewRoom r
        where (r.startsAt >= :from and r.startsAt < :to)
          or (r.startsAt is null and r.opensAt >= :from and r.opensAt < :to)
        order by coalesce(r.startsAt, r.opensAt), r.id
        """,
    )
    fun findAllOfDay(
        from: Instant,
        to: Instant,
    ): List<InterviewRoom>

    /**
     * 인원 검사를 기다리는 방. 취소되지 않았고 검사하지 않았고 시작 시각이 [startsBefore] 이하인(예약 마감이 지난) 방을
     * (시작 시각, ID) 순으로 주되 `(afterStartsAt, afterId)` 뒤의 것만 준다. 앞 방이 계속 실패해도 뒤 방으로 넘어가도록
     * 호출하는 쪽이 마지막 방을 커서로 넘긴다. 부분 색인 `idx_interview_room_capacity_unchecked`를 탄다.
     */
    @Query(
        """
        select r.id as id, r.startsAt as startsAt from InterviewRoom r
        where r.canceledAt is null and r.capacityCheckedAt is null and r.startsAt <= :startsBefore
          and (r.startsAt > :afterStartsAt or (r.startsAt = :afterStartsAt and r.id > :afterId))
        order by r.startsAt, r.id
        """,
    )
    fun findAwaitingCapacityCheck(
        startsBefore: Instant,
        afterStartsAt: Instant,
        afterId: Long,
        pageable: Pageable,
    ): List<AwaitingRoom>

    /**
     * 노쇼 확정을 기다리는 방. 확정하지 않았고 시작 시각이 [startsBefore] 이하이며 마감 인원 검사가 끝난(검사했거나 취소된) 방이다.
     * 인원 검사보다 먼저 확정하면 마감 때 환불됐어야 할 예약자가 노쇼가 된다. 취소된 방도 미출석자는 노쇼다.
     * 커서는 [findAwaitingCapacityCheck]와 같고 부분 색인 `idx_interview_room_attendance_unchecked`를 탄다.
     */
    @Query(
        """
        select r.id as id, r.startsAt as startsAt from InterviewRoom r
        where r.attendanceCheckedAt is null and r.startsAt <= :startsBefore
          and (r.capacityCheckedAt is not null or r.canceledAt is not null)
          and (r.startsAt > :afterStartsAt or (r.startsAt = :afterStartsAt and r.id > :afterId))
        order by r.startsAt, r.id
        """,
    )
    fun findAwaitingAttendanceCheck(
        startsBefore: Instant,
        afterStartsAt: Instant,
        afterId: Long,
        pageable: Pageable,
    ): List<AwaitingRoom>

    /** 종료 보고 없이 [startedBefore] 이전에 시작한, 노쇼를 확정하지 않은 자유방. 커서 없이 모두 준다 */
    @Query(
        """
        select r.id from InterviewRoom r
        where r.startsAt is null and r.startedAt <= :startedBefore and r.attendanceCheckedAt is null
        order by r.id
        """,
    )
    fun findOnDemandAwaitingAttendanceCheck(startedBefore: Instant): List<Long>

    /** [findAwaitingCapacityCheck]와 [findAwaitingAttendanceCheck]의 한 줄 */
    interface AwaitingRoom {
        val id: Long
        val startsAt: Instant
    }

    /** 종료 시각만 DB에서 다시 읽는다. 엔티티가 아니라 값을 고르므로 먼저 읽어 둔 방이 캐시에 있어도 최신 값이다 */
    @Query("select r.finishedAt from InterviewRoom r where r.id = :id")
    fun findFinishedAt(id: Long): Instant?

    /** 취소할 방을 잠그고 읽는다. 예약이 들어오는 트랜잭션도 이 행을 잠가 취소와 순서를 맞춘다 (순서 2) */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from InterviewRoom r where r.id = :id")
    fun findByIdForUpdate(id: Long): InterviewRoom?

    /**
     * 자리를 차지하는 예약(`CANCELED`가 아닌 것)을 방·역할별로 센다. 예약이 없는 방은 행이 없다.
     * 탈퇴한 회원의 예약은 세지 않는다 (ACC-13). 탈퇴해도 예약 행과 회원 행이 남기 때문에 회원 상태를 함께 본다.
     */
    @Query(
        value =
            """
            SELECT v.room_id AS roomId, v.role AS role, count(*) AS taken
            FROM reservation v
            JOIN member m ON m.id = v.member_id
            WHERE v.room_id IN (:roomIds) AND v.status <> 'CANCELED' AND m.status <> 'WITHDRAWN'
            GROUP BY v.room_id, v.role
            """,
        nativeQuery = true,
    )
    fun seatCounts(roomIds: Collection<Long>): List<SeatCount>
}
