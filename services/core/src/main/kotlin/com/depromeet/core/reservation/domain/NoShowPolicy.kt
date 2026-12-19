package com.depromeet.core.reservation.domain

import java.time.Duration

/** 노쇼 판정과 이용 제한 (정책 INT-01, MEM-11) */
object NoShowPolicy {
    /** 대기실 오픈부터 노쇼 판정 시각까지 */
    val DEADLINE: Duration = Duration.ofMinutes(10)

    /** 판정 시각 직전에 들어온 참가자의 출석 기록을 기다리는 여유. realtime의 gRPC 제한 시간(5초)보다 길다 */
    val RECORD_MARGIN: Duration = Duration.ofMinutes(1)

    /** 경고 2회의 제한 기간. 2회 기준은 [com.depromeet.core.member.repository.MemberRepository.addNoShowWarning]에 있다 */
    val RESTRICTION: Duration = Duration.ofDays(7)
}
