package com.depromeet.core.reservation.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class ActivityLevelTest {
    @ParameterizedTest
    @CsvSource(
        "0, 1, 2, 3",
        "2, 1, 2, 1",
        "3, 2, 3, 5",
        "7, 2, 3, 1",
        "8, 3, 4, 7",
        "14, 3, 4, 1",
        "15, 4, 5, 15",
        "29, 4, 5, 1",
    )
    fun `경계 횟수에서 레벨과 다음 레벨까지 남은 횟수`(
        count: Int,
        current: Int,
        next: Int,
        toNext: Int,
    ) {
        val level = ActivityLevel.of(count)
        assertThat(level.current).isEqualTo(current)
        assertThat(level.next).isEqualTo(next)
        assertThat(level.interviewsToNext).isEqualTo(toNext)
    }

    @ParameterizedTest
    @CsvSource("30", "100")
    fun `최고 레벨이면 다음이 없다`(count: Int) {
        val level = ActivityLevel.of(count)
        assertThat(level.current).isEqualTo(5)
        assertThat(level.next).isNull()
        assertThat(level.interviewsToNext).isNull()
    }
}
