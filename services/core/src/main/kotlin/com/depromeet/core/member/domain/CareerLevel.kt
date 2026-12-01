package com.depromeet.core.member.domain

/**
 * 온보딩에서 사용자가 고른 경력 칸. 이름에 경계를 넣어 기준이 바뀌어도 저장된 값의 뜻이 그대로다 (ADR-0023).
 * 딱 3년처럼 두 칸에 걸치면 사용자가 고른다.
 */
enum class CareerLevel {
    /** 신입 */
    UNDER_1Y,

    /** 1~3년 */
    Y1_TO_3,

    /** 3년 이상 */
    OVER_3Y,
}
