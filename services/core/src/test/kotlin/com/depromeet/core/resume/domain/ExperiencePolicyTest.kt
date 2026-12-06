package com.depromeet.core.resume.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Clock
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneOffset

/** 규칙: docs/design/resume.md 「입력 규칙」 */
class ExperiencePolicyTest {
    @Test
    fun `제목은 보이는 글자로 50자까지`() {
        assertThat(ExperiencePolicy.isValidTitle("가".repeat(50))).isTrue()
        assertThat(ExperiencePolicy.isValidTitle("가".repeat(51))).isFalse()
        // 결합 문자가 붙은 é(e + U+0301)는 코드 포인트 2개지만 보이는 글자로는 1자
        assertThat(ExperiencePolicy.isValidTitle("e\u0301".repeat(50))).isTrue()
        assertThat(ExperiencePolicy.isValidTitle("e\u0301".repeat(51))).isFalse()
    }

    @Test
    fun `역할은 30자, 내용은 700자까지`() {
        assertThat(ExperiencePolicy.isValidRole("가".repeat(30))).isTrue()
        assertThat(ExperiencePolicy.isValidRole("가".repeat(31))).isFalse()
        assertThat(ExperiencePolicy.isValidDescription("가".repeat(700))).isTrue()
        assertThat(ExperiencePolicy.isValidDescription("가".repeat(701))).isFalse()
    }

    @ParameterizedTest
    @ValueSource(strings = ["", " ", "   ", "　", "\n"])
    fun `빈 값이나 공백만 있으면 거절`(raw: String) {
        assertThat(ExperiencePolicy.isValidTitle(raw)).isFalse()
        assertThat(ExperiencePolicy.isValidDescription(raw)).isFalse()
    }

    @Test
    fun `앞뒤 공백은 그대로 받는다`() {
        assertThat(ExperiencePolicy.isValidTitle("  서비스 개선  ")).isTrue()
    }

    @ParameterizedTest
    @ValueSource(strings = ["서비스\n개선", "서비스\t개선", "서비스\r\n개선", "서비스\u0000개선", "서비스\u007F개선"])
    fun `제목과 역할에는 줄바꿈을 포함한 제어 문자를 받지 않는다`(raw: String) {
        assertThat(ExperiencePolicy.isValidTitle(raw)).isFalse()
        assertThat(ExperiencePolicy.isValidRole(raw)).isFalse()
    }

    @Test
    fun `내용은 줄바꿈 LF만 받는다`() {
        assertThat(ExperiencePolicy.isValidDescription("첫 줄\n둘째 줄")).isTrue()
        assertThat(ExperiencePolicy.isValidDescription("첫 줄\r\n둘째 줄")).isFalse()
        assertThat(ExperiencePolicy.isValidDescription("첫 줄\t둘째 줄")).isFalse()
    }

    @Test
    fun `보이는 글자 수가 맞아도 컬럼에 안 들어갈 만큼 코드 포인트가 많으면 거절`() {
        // 결합 문자 14개를 붙인 a: 보이는 글자 1자, 코드 포인트 15개. 50자면 750개로 VARCHAR(500)을 넘는다
        val longChar = "a" + "\u0301".repeat(14)
        assertThat(ExperiencePolicy.isValidTitle(longChar)).isTrue()
        assertThat(ExperiencePolicy.isValidTitle(longChar.repeat(50))).isFalse()
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "수달🦦", "👍", "👍🏽", "🇰🇷", "1️⃣", "👨‍👩‍👧",
            // 기본은 글자 모양이지만 U+FE0F가 붙어 그림이 된 것
            "❤️", "✔️",
            // 이모지를 만드는 문자만 따로: ZWJ, U+FE0F, 키캡, 태그 문자
            "노\u200D을", "노\uFE0F", "1\u20E3", "노\uDB40\uDC61",
        ],
    )
    fun `그림 이모지와 이모지를 만드는 문자는 거절`(raw: String) {
        assertThat(ExperiencePolicy.isValidTitle(raw)).isFalse()
        assertThat(ExperiencePolicy.isValidRole(raw)).isFalse()
        assertThat(ExperiencePolicy.isValidDescription(raw)).isFalse()
    }

    @ParameterizedTest
    @ValueSource(strings = ["★ 리드", "▶ 기획", "✔ 완료", "© 2024", "™", "♥", "❤", "→", "·", "①", "※", "■ 개발"])
    fun `글자 모양 기호는 받는다`(raw: String) {
        assertThat(ExperiencePolicy.isValidTitle(raw)).isTrue()
    }

    @Test
    fun `월은 YYYY-MM 형식만 받는다`() {
        assertThat(ExperiencePolicy.parseMonth("2024-03")).isEqualTo(YearMonth.of(2024, 3))
        listOf("2024-3", "2024-13", "2024-00", "24-03", "2024-03-01", "2024/03", "", " 2024-03").forEach {
            assertThat(ExperiencePolicy.parseMonth(it)).`as`(it).isNull()
        }
    }

    @Test
    fun `시작은 종료 이하, 둘 다 이번 달 이하`() {
        val now = YearMonth.of(2026, 12)
        val march = YearMonth.of(2024, 3)
        assertThat(ExperiencePolicy.isValidPeriod(march, null, now)).isTrue()
        assertThat(ExperiencePolicy.isValidPeriod(march, march, now)).isTrue()
        assertThat(ExperiencePolicy.isValidPeriod(now, null, now)).isTrue()
        assertThat(ExperiencePolicy.isValidPeriod(now, now, now)).isTrue()
        assertThat(ExperiencePolicy.isValidPeriod(march, YearMonth.of(2024, 2), now)).isFalse()
        assertThat(ExperiencePolicy.isValidPeriod(now.plusMonths(1), null, now)).isFalse()
        assertThat(ExperiencePolicy.isValidPeriod(march, now.plusMonths(1), now)).isFalse()
    }

    @Test
    fun `이번 달은 한국 시각으로 정한다`() {
        // UTC 11월 30일 15:00 = 한국 12월 1일 00:00
        val clock = Clock.fixed(Instant.parse("2026-11-30T15:00:00Z"), ZoneOffset.UTC)
        assertThat(ExperiencePolicy.thisMonth(clock)).isEqualTo(YearMonth.of(2026, 12))
        val before = Clock.fixed(Instant.parse("2026-11-30T14:59:59Z"), ZoneOffset.UTC)
        assertThat(ExperiencePolicy.thisMonth(before)).isEqualTo(YearMonth.of(2026, 11))
    }
}
