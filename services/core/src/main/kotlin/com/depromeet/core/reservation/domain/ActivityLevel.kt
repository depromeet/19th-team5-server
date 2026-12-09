package com.depromeet.core.reservation.domain

/**
 * 활동 레벨 (정책 ONB-11). 저장하지 않고 면접 횟수로 계산한다.
 * 기준은 3/8/15/30회이고, 레벨 이름은 피그마 값이 정해지면 [NAMES]만 바꾼다(지금은 개발 임시값).
 *
 * [current]는 1부터, [next]와 [interviewsToNext]는 최고 레벨이면 null이다.
 */
data class ActivityLevel(
    val current: Int,
    val name: String,
    val next: Int?,
    val interviewsToNext: Int?,
) {
    companion object {
        /** 각 레벨에 처음 닿는 면접 횟수. 첫 값은 0이라 누구나 1레벨이다 */
        private val STARTS = listOf(0, 3, 8, 15, 30)

        /** 개발 임시값. 피그마의 레벨 이름으로 교체한다 */
        private val NAMES = listOf("활동 레벨 1", "활동 레벨 2", "활동 레벨 3", "활동 레벨 4", "활동 레벨 5")

        fun of(interviewCount: Int): ActivityLevel {
            val index = STARTS.indexOfLast { it <= interviewCount }.coerceAtLeast(0)
            val hasNext = index + 1 < STARTS.size
            return ActivityLevel(
                current = index + 1,
                name = NAMES[index],
                next = if (hasNext) index + 2 else null,
                interviewsToNext = if (hasNext) STARTS[index + 1] - interviewCount else null,
            )
        }
    }
}
