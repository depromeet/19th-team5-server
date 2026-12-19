package com.depromeet.core.reservation.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant

/** 평가 마감: 면접이 끝난 날(한국 시각) 23:59:59 (정책 EVL-01) */
class EvaluationPolicyTest {
    @Test
    fun `마감은 면접 당일 23시 59분 59초 한국 시각이다`() {
        // 2026-12-10 20:00 KST 시작, 20:30 종료
        val startsAt = Instant.parse("2026-12-10T11:00:00Z")

        assertThat(EvaluationPolicy.deadline(startsAt)).isEqualTo(Instant.parse("2026-12-10T14:59:59Z"))
    }

    @Test
    fun `한국 시각 자정 직후에 시작한 면접도 그날 밤에 마감한다`() {
        // 2026-12-11 00:00 KST 시작 = 2026-12-10 15:00 UTC. UTC 날짜로 계산하면 하루 어긋난다
        val startsAt = Instant.parse("2026-12-10T15:00:00Z")

        assertThat(EvaluationPolicy.deadline(startsAt)).isEqualTo(Instant.parse("2026-12-11T14:59:59Z"))
    }

    @Test
    fun `자정을 걸친 면접은 끝난 날 밤에 마감해 마감이 면접 종료보다 앞서지 않는다`() {
        // 2026-12-10 23:45 KST 시작, 12-11 00:15 KST 종료
        val startsAt = Instant.parse("2026-12-10T14:45:00Z")

        assertThat(EvaluationPolicy.deadline(startsAt)).isEqualTo(Instant.parse("2026-12-11T14:59:59Z"))
        assertThat(EvaluationPolicy.deadline(startsAt)).isAfter(EvaluationPolicy.interviewEndsAt(startsAt))
    }

    @Test
    fun `종료가 23시 59분 59초 이후 초 미만이어도 제출 구간이 비지 않는다`() {
        // 2026-12-10 23:29:59.5 KST 시작, 23:59:59.5 종료. 당일 마감 23:59:59는 종료보다 앞선다
        val startsAt = Instant.parse("2026-12-10T14:29:59.500Z")
        val endsAt = EvaluationPolicy.interviewEndsAt(startsAt)

        assertThat(EvaluationPolicy.deadline(startsAt)).isEqualTo(Instant.parse("2026-12-10T15:00:00Z"))
        assertThat(EvaluationPolicy.isOpenAt(startsAt, endsAt)).isTrue()
        assertThat(EvaluationPolicy.isOpenAt(startsAt, EvaluationPolicy.deadline(startsAt))).isTrue()
    }

    @Test
    fun `종료가 정확히 23시 59분 59초면 마감은 그 시각 그대로다`() {
        // 2026-12-10 23:29:59 KST 시작, 23:59:59 종료. 종료 정각에 낼 수 있어 구간이 비지 않는다
        val startsAt = Instant.parse("2026-12-10T14:29:59Z")
        val endsAt = EvaluationPolicy.interviewEndsAt(startsAt)

        assertThat(EvaluationPolicy.deadline(startsAt)).isEqualTo(Instant.parse("2026-12-10T14:59:59Z"))
        assertThat(EvaluationPolicy.isOpenAt(startsAt, endsAt)).isTrue()
    }

    @Test
    fun `키워드는 그룹마다 1개 이상이면 되고 상한이 없다`() {
        val good = EvaluationKeyword.entries.filter { it.group == EvaluationKeywordGroup.GOOD }
        val improve = EvaluationKeyword.entries.filter { it.group == EvaluationKeywordGroup.IMPROVEMENT && it != EvaluationKeyword.NONE }

        assertThat(EvaluationPolicy.isValidKeywords(emptyList(), EvaluationKeywordGroup.GOOD)).isFalse()
        assertThat(EvaluationPolicy.isValidKeywords(good.take(1), EvaluationKeywordGroup.GOOD)).isTrue()
        assertThat(EvaluationPolicy.isValidKeywords(good, EvaluationKeywordGroup.GOOD)).isTrue()
        assertThat(EvaluationPolicy.isValidKeywords(improve, EvaluationKeywordGroup.IMPROVEMENT)).isTrue()
    }

    @Test
    fun `중복과 다른 그룹의 키워드는 거절한다`() {
        assertThat(
            EvaluationPolicy.isValidKeywords(
                listOf(EvaluationKeyword.TOO_FAST, EvaluationKeyword.TOO_FAST),
                EvaluationKeywordGroup.IMPROVEMENT,
            ),
        ).isFalse()
        assertThat(EvaluationPolicy.isValidKeywords(listOf(EvaluationKeyword.TOO_FAST), EvaluationKeywordGroup.GOOD)).isFalse()
    }

    @Test
    fun `없어요는 다른 아쉬운 점과 함께 고를 수 없다`() {
        assertThat(EvaluationPolicy.isValidKeywords(listOf(EvaluationKeyword.NONE), EvaluationKeywordGroup.IMPROVEMENT)).isTrue()
        assertThat(
            EvaluationPolicy.isValidKeywords(
                listOf(EvaluationKeyword.NONE, EvaluationKeyword.TOO_LONG),
                EvaluationKeywordGroup.IMPROVEMENT,
            ),
        ).isFalse()
        assertThat(
            EvaluationPolicy.isValidKeywords(
                listOf(EvaluationKeyword.TOO_LONG, EvaluationKeyword.NONE),
                EvaluationKeywordGroup.IMPROVEMENT,
            ),
        ).isFalse()
    }
}
