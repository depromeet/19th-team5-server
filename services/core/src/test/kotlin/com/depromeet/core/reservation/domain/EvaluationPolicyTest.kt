package com.depromeet.core.reservation.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant

/** 평가 마감: 면접이 끝난 날(한국 시각) 23:59:59 (정책 EVL-01) */
class EvaluationPolicyTest {
    @Test
    fun `마감은 면접 당일 23시 59분 59초 한국 시각이다`() {
        // 2026-12-10 20:00 KST 시작, 20:50 종료
        val endsAt = Instant.parse("2026-12-10T11:00:00Z") + RoomStatus.SLOT_LENGTH

        assertThat(EvaluationPolicy.deadline(endsAt)).isEqualTo(Instant.parse("2026-12-10T14:59:59Z"))
    }

    @Test
    fun `한국 시각 자정 직후에 시작한 면접도 그날 밤에 마감한다`() {
        // 2026-12-11 00:00 KST 시작 = 2026-12-10 15:00 UTC. UTC 날짜로 계산하면 하루 어긋난다
        val endsAt = Instant.parse("2026-12-10T15:00:00Z") + RoomStatus.SLOT_LENGTH

        assertThat(EvaluationPolicy.deadline(endsAt)).isEqualTo(Instant.parse("2026-12-11T14:59:59Z"))
    }

    @Test
    fun `자정을 걸친 면접은 끝난 날 밤에 마감해 마감이 면접 종료보다 앞서지 않는다`() {
        // 2026-12-10 23:45 KST 시작, 12-11 00:15 KST 종료
        val endsAt = Instant.parse("2026-12-10T14:45:00Z") + RoomStatus.SLOT_LENGTH

        assertThat(EvaluationPolicy.deadline(endsAt)).isEqualTo(Instant.parse("2026-12-11T14:59:59Z"))
        assertThat(EvaluationPolicy.deadline(endsAt)).isAfter(endsAt)
    }

    @Test
    fun `종료가 23시 59분 59초 이후 초 미만이어도 제출 구간이 비지 않는다`() {
        // 2026-12-10 23:09:59.5 KST 시작, 23:59:59.5 종료. 당일 마감 23:59:59는 종료보다 앞선다
        val endsAt = Instant.parse("2026-12-10T14:09:59.500Z") + RoomStatus.SLOT_LENGTH

        assertThat(EvaluationPolicy.deadline(endsAt)).isEqualTo(Instant.parse("2026-12-10T15:00:00Z"))
        assertThat(EvaluationPolicy.isOpenAt(endsAt, endsAt)).isTrue()
        assertThat(EvaluationPolicy.isOpenAt(endsAt, EvaluationPolicy.deadline(endsAt))).isTrue()
    }

    @Test
    fun `종료가 정확히 23시 59분 59초면 마감은 그 시각 그대로다`() {
        // 2026-12-10 23:09:59 KST 시작, 23:59:59 종료. 종료 정각에 낼 수 있어 구간이 비지 않는다
        val endsAt = Instant.parse("2026-12-10T14:09:59Z") + RoomStatus.SLOT_LENGTH

        assertThat(EvaluationPolicy.deadline(endsAt)).isEqualTo(Instant.parse("2026-12-10T14:59:59Z"))
        assertThat(EvaluationPolicy.isOpenAt(endsAt, endsAt)).isTrue()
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

    // 2026-12-10 20:00 KST 시작. 대기실 20:00~20:20, 면접 20:20~20:50, 공개는 12-11 00:00 KST(= 12-10 15:00Z)
    private val endsAt = Instant.parse("2026-12-10T11:00:00Z") + RoomStatus.SLOT_LENGTH
    private val interviewStartsAt = Instant.parse("2026-12-10T11:20:00Z")
    private val publication = Instant.parse("2026-12-10T15:00:00Z")

    @Test
    fun `전원이 냈으면 마지막 제출 시각에 열린다`() {
        val last = Instant.parse("2026-12-10T12:10:00Z")

        assertThat(EvaluationPolicy.resultOpenedAt(endsAt, listOf(Instant.parse("2026-12-10T12:00:00Z"), last), true)).isEqualTo(last)
    }

    @Test
    fun `전원이 내지 않았으면 당일 24시에 열린다`() {
        assertThat(EvaluationPolicy.resultOpenedAt(endsAt, listOf(Instant.parse("2026-12-10T12:00:00Z")), false)).isEqualTo(publication)
        assertThat(EvaluationPolicy.resultOpenedAt(endsAt, emptyList(), false)).isEqualTo(publication)
    }

    @Test
    fun `제출 시각이 24시보다 늦게 잡혀도 24시를 넘기지 않는다`() {
        assertThat(EvaluationPolicy.resultOpenedAt(endsAt, listOf(publication.plusSeconds(5)), true)).isEqualTo(publication)
    }

    @Test
    fun `면접 길이는 대기실이 끝난 시각부터 실제 종료까지 분 단위로 내림한다`() {
        assertThat(EvaluationPolicy.interviewMinutes(interviewStartsAt, endsAt, null)).isEqualTo(30)
        assertThat(EvaluationPolicy.interviewMinutes(interviewStartsAt, endsAt, Instant.parse("2026-12-10T11:50:00Z"))).isEqualTo(30)
        assertThat(EvaluationPolicy.interviewMinutes(interviewStartsAt, endsAt, Instant.parse("2026-12-10T11:32:59Z"))).isEqualTo(12)
    }

    @Test
    fun `조기 종료가 면접 시작보다 앞서면 0분이고 정상 종료보다 늦은 통지는 30분으로 자른다`() {
        assertThat(EvaluationPolicy.interviewMinutes(interviewStartsAt, endsAt, Instant.parse("2026-12-10T11:10:00Z"))).isEqualTo(0)
        assertThat(EvaluationPolicy.interviewMinutes(interviewStartsAt, endsAt, Instant.parse("2026-12-10T12:30:00Z"))).isEqualTo(30)
    }
}
