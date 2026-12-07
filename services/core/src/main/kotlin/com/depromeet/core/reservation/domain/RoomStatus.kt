package com.depromeet.core.reservation.domain

import java.time.Duration
import java.time.Instant

/** 방 상태 (docs/design/reservation.md 「방 상태 계산」). 저장하지 않고 요청 시각으로 계산한다 */
enum class RoomStatus {
    OPEN,
    LOCKED,
    WAITING,
    IN_PROGRESS,
    FINISHED,
    CANCELED,
    ;

    companion object {
        /** 이 시각부터 예약·취소가 잠긴다 */
        val LOCK_BEFORE_START: Duration = Duration.ofHours(1)

        /** 이 시각부터 입장을 기다린다 */
        val WAITING_BEFORE_START: Duration = Duration.ofMinutes(15)

        /** 면접 길이. 수동 종료(RUN-10)가 생기기 전까지 고정이다 */
        val INTERVIEW_LENGTH: Duration = Duration.ofMinutes(30)

        /** 경계 시각은 뒤 상태에 넣는다. 취소를 가장 먼저 본다 */
        fun of(
            startsAt: Instant,
            canceledAt: Instant?,
            now: Instant,
        ): RoomStatus =
            when {
                canceledAt != null -> CANCELED
                now < startsAt - LOCK_BEFORE_START -> OPEN
                now < startsAt - WAITING_BEFORE_START -> LOCKED
                now < startsAt -> WAITING
                now < startsAt + INTERVIEW_LENGTH -> IN_PROGRESS
                else -> FINISHED
            }
    }
}
