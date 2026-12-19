package com.depromeet.core.reservation.domain

/** 방을 진행할 수 있는 최소 인원 (정책 RSV-03, INT-04): 면접자와 면접관이 각 1명 이상이고 합쳐서 3명 이상. 1:2, 2:1, 2:2만 진행한다 */
object RoomCapacityPolicy {
    const val MIN_TOTAL = 3

    fun canRun(
        interviewees: Int,
        interviewers: Int,
    ): Boolean = interviewees >= 1 && interviewers >= 1 && interviewees + interviewers >= MIN_TOTAL
}
