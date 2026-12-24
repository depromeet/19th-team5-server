package com.depromeet.core.reservation.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

enum class RoomType { PERSONALITY }

/** 방이 취소된 이유. 운영자 화면과 방 취소 알림이 보여 준다 */
enum class RoomCancelReason {
    OPERATOR,
    UNDERSTAFFED,
}

/**
 * 면접방. 운영자가 등록한다 (docs/design/reservation.md).
 * 상태는 저장하지 않고 [status]로 계산한다. 저장하는 상태는 취소([canceledAt]) 하나다.
 * 입력 규칙은 [InterviewRoomPolicy]가 확인한 뒤에 만든다.
 */
@Entity
@Table(name = "interview_room")
class InterviewRoom(
    title: String,
    roomType: RoomType,
    startsAt: Instant,
    opensAt: Instant,
    intervieweeSeats: Int,
    interviewerSeats: Int,
    now: Instant,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    @Column(nullable = false)
    var title: String = title
        protected set

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var roomType: RoomType = roomType
        protected set

    @Column(nullable = false)
    var startsAt: Instant = startsAt
        protected set

    @Column(nullable = false)
    var opensAt: Instant = opensAt
        protected set

    @Column(nullable = false)
    var intervieweeSeats: Short = intervieweeSeats.toShort()
        protected set

    @Column(nullable = false)
    var interviewerSeats: Short = interviewerSeats.toShort()
        protected set

    /** null이 아니면 취소된 방. 행은 지우지 않는다 */
    @Column
    var canceledAt: Instant? = null
        protected set

    /** 취소된 방에만 있다 */
    @Enumerated(EnumType.STRING)
    @Column
    var cancelReason: RoomCancelReason? = null
        protected set

    /** 예약 마감 뒤 인원을 검사한 시각. null이면 아직 검사하지 않았다 (INT-04) */
    @Column
    var capacityCheckedAt: Instant? = null
        protected set

    /** 대기실 노쇼를 확정한 시각. null이면 아직 확정하지 않았다 (INT-01) */
    @Column
    var attendanceCheckedAt: Instant? = null
        protected set

    /** realtime이 알린 실제 종료 시각. 알림이 없으면 null이고 시작 50분 뒤에 끝난 것으로 본다 (INT-08) */
    @Column
    var finishedAt: Instant? = null
        protected set

    @Column(nullable = false, updatable = false)
    var createdAt: Instant = now
        protected set

    @Column(nullable = false)
    var updatedAt: Instant = now
        protected set

    fun status(now: Instant): RoomStatus = RoomStatus.of(startsAt, canceledAt, now)

    /** 운영자에게 보여 주는 상태. 일찍 끝난 방은 실제 종료 시각부터 `FINISHED`다 */
    fun statusForAdmin(now: Instant): RoomStatus {
        val finished = finishedAt?.let { it <= now } == true
        return if (canceledAt == null && finished) RoomStatus.FINISHED else status(now)
    }

    /** 공개 전이면 회원에게 없는 방이다 */
    fun isOpenedAt(now: Instant): Boolean = opensAt <= now

    fun seatsOf(role: ReservationRole): Int =
        when (role) {
            ReservationRole.INTERVIEWEE -> intervieweeSeats.toInt()
            ReservationRole.INTERVIEWER -> interviewerSeats.toInt()
        }

    fun markCapacityChecked(now: Instant) {
        capacityCheckedAt = now
        updatedAt = now
    }

    fun markAttendanceChecked(now: Instant) {
        attendanceCheckedAt = now
        updatedAt = now
    }

    /** 이미 끝난 방은 처음 알린 시각을 그대로 둔다 */
    fun finish(
        finishTime: Instant,
        now: Instant,
    ) {
        if (finishedAt != null) return
        finishedAt = finishTime
        updatedAt = now
    }

    /** 이미 취소된 방은 처음 취소한 시각과 이유를 그대로 둔다 */
    fun cancel(
        reason: RoomCancelReason,
        now: Instant,
    ) {
        if (canceledAt != null) return
        canceledAt = now
        cancelReason = reason
        updatedAt = now
    }
}
