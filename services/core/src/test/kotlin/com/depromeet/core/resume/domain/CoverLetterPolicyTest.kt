package com.depromeet.core.resume.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** 규칙: docs/design/resume.md `cover_letter`. 길이는 개발 임시값이다 */
class CoverLetterPolicyTest {
    @Test
    fun `제목은 보이는 글자로 50자까지`() {
        assertThat(CoverLetterPolicy.isValidTitle("가".repeat(50))).isTrue()
        assertThat(CoverLetterPolicy.isValidTitle("가".repeat(51))).isFalse()
        assertThat(CoverLetterPolicy.isValidTitle("é".repeat(50))).isTrue()
        assertThat(CoverLetterPolicy.isValidTitle("é".repeat(51))).isFalse()
    }

    @Test
    fun `본문은 보이는 글자로 1500자까지`() {
        assertThat(CoverLetterPolicy.isValidContent("가".repeat(1500))).isTrue()
        assertThat(CoverLetterPolicy.isValidContent("가".repeat(1501))).isFalse()
        assertThat(CoverLetterPolicy.isValidContent("é".repeat(1500))).isTrue()
        assertThat(CoverLetterPolicy.isValidContent("é".repeat(1501))).isFalse()
    }

    @ParameterizedTest
    @ValueSource(strings = ["", " ", "　", "\n", " \n "])
    fun `빈 값이나 공백만 있으면 거절`(raw: String) {
        assertThat(CoverLetterPolicy.isValidTitle(raw)).isFalse()
        assertThat(CoverLetterPolicy.isValidContent(raw)).isFalse()
    }

    @Test
    fun `앞뒤 공백은 그대로 받는다`() {
        assertThat(CoverLetterPolicy.isValidTitle("  제목  ")).isTrue()
        assertThat(CoverLetterPolicy.isValidContent("  본문  ")).isTrue()
    }

    @Test
    fun `줄바꿈은 본문만 받고 다른 제어 문자는 둘 다 거절`() {
        assertThat(CoverLetterPolicy.isValidContent("첫 줄\n둘째 줄")).isTrue()
        assertThat(CoverLetterPolicy.isValidTitle("첫 줄\n둘째 줄")).isFalse()
        assertThat(CoverLetterPolicy.isValidContent("a\tb")).isFalse()
        assertThat(CoverLetterPolicy.isValidTitle("a\u0000b")).isFalse()
    }

    @ParameterizedTest
    @ValueSource(strings = ["😀", "❤️", "👍🏽", "🇰🇷", "1️⃣"])
    fun `그림 이모지는 거절`(emoji: String) {
        assertThat(CoverLetterPolicy.isValidTitle("제목$emoji")).isFalse()
        assertThat(CoverLetterPolicy.isValidContent("본문$emoji")).isFalse()
    }

    @ParameterizedTest
    @ValueSource(strings = ["★", "▶", "✔", "©"])
    fun `글자 모양 기호는 받는다`(symbol: String) {
        assertThat(CoverLetterPolicy.isValidTitle("제목$symbol")).isTrue()
        assertThat(CoverLetterPolicy.isValidContent("본문$symbol")).isTrue()
    }
}
