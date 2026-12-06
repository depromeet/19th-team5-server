package com.depromeet.core.resume.domain

import java.text.BreakIterator
import java.time.Clock
import java.time.YearMonth
import java.time.ZoneId

/**
 * 경험·경력 입력 규칙 (docs/design/resume.md 「입력 규칙」). 받은 값을 고치지 않고 그대로 검사한다.
 *
 * - 글자 수는 화면에 보이는 글자(확장 자소 클러스터)로 센다. 프론트 카운터(`Intl.Segmenter`)와 같은 숫자가 나온다 (ADR-0025와 같은 방식)
 * - 공백만 있으면 빈 값으로 보고 거절한다. 앞뒤 공백은 지우지 않고 그대로 둔다
 * - 제어 문자는 거절한다. 내용(`description`)의 줄바꿈 `\n`만 받는다
 * - 그림 이모지는 거절한다 (자소서와 같은 규칙). 글자 모양 기호(★ ▶ ✔ ©)는 받는다
 * - 월은 `YYYY-MM`. 시작 ≤ 종료, 둘 다 이번 달(한국 시각) 이하. 종료가 없으면 재직 중
 */
object ExperiencePolicy {
    const val TITLE_MAX = 50
    const val ROLE_MAX = 30
    const val DESCRIPTION_MAX = 700

    /** 컬럼 크기(VARCHAR)는 글자 수 × 이 값이다. 보이는 글자 수가 맞아도 코드 포인트가 이보다 많으면 DB에 들어가지 않으므로 함께 막는다 */
    const val MAX_CODE_POINTS_PER_CHAR = 10

    /** 「이번 달」을 정하는 시간대 (COM-02) */
    val ZONE: ZoneId = ZoneId.of("Asia/Seoul")

    private val MONTH = Regex("""\d{4}-\d{2}""")

    fun isValidTitle(raw: String): Boolean = isValidText(raw, TITLE_MAX, allowNewline = false)

    fun isValidRole(raw: String): Boolean = isValidText(raw, ROLE_MAX, allowNewline = false)

    fun isValidDescription(raw: String): Boolean = isValidText(raw, DESCRIPTION_MAX, allowNewline = true)

    /** `2024-03`만 받는다. `2024-3`, `2024-13`, `2024-03-01`은 null */
    fun parseMonth(raw: String): YearMonth? {
        if (!MONTH.matches(raw)) return null
        return runCatching { YearMonth.parse(raw) }.getOrNull()
    }

    fun isValidPeriod(
        start: YearMonth,
        end: YearMonth?,
        thisMonth: YearMonth,
    ): Boolean = start <= thisMonth && (end == null || (start <= end && end <= thisMonth))

    fun thisMonth(clock: Clock): YearMonth = YearMonth.now(clock.withZone(ZONE))

    private fun isValidText(
        raw: String,
        max: Int,
        allowNewline: Boolean,
    ): Boolean {
        if (raw.isBlank()) return false
        if (raw.any { Character.isISOControl(it) && !(allowNewline && it == '\n') }) return false
        if (raw.codePoints().anyMatch(::isEmoji)) return false
        if (raw.codePointCount(0, raw.length) > max * MAX_CODE_POINTS_PER_CHAR) return false
        return countChars(raw) <= max
    }

    /**
     * 그림 이모지와 이모지를 만드는 문자. 기본으로 컬러 그림으로 보이는 문자(Emoji_Presentation)와,
     * 다른 문자를 이모지로 바꾸거나 잇는 문자(U+FE0F, ZWJ, 키캡, 피부색, 국기 문자, 태그 문자)를 막는다.
     * ★ ▶ ✔ © ™ ♥처럼 기본이 글자 모양인 기호는 받는다. 이력서의 글머리 기호로 쓰인다. 뒤에 U+FE0F가 붙어 그림이 되면 막힌다
     */
    private fun isEmoji(codePoint: Int): Boolean =
        Character.isEmojiPresentation(codePoint) ||
            Character.isEmojiModifier(codePoint) ||
            codePoint == VARIATION_EMOJI ||
            codePoint == ZWJ ||
            codePoint == KEYCAP ||
            codePoint in REGIONAL_INDICATORS ||
            codePoint in TAGS

    private const val VARIATION_EMOJI = 0xFE0F
    private const val ZWJ = 0x200D
    private const val KEYCAP = 0x20E3
    private val REGIONAL_INDICATORS = 0x1F1E6..0x1F1FF
    private val TAGS = 0xE0020..0xE007F

    private fun countChars(raw: String): Int {
        val chars = BreakIterator.getCharacterInstance().apply { setText(raw) }
        var count = 0
        while (chars.next() != BreakIterator.DONE) count++
        return count
    }
}
