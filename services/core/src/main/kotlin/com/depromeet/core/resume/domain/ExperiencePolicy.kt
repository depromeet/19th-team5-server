package com.depromeet.core.resume.domain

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

    /** 「이번 달」을 정하는 시간대 (COM-02) */
    val ZONE: ZoneId = ZoneId.of("Asia/Seoul")

    private val MONTH = Regex("""\d{4}-\d{2}""")

    fun isValidTitle(raw: String): Boolean = ResumeText.isValid(raw, TITLE_MAX, allowNewline = false)

    fun isValidRole(raw: String): Boolean = ResumeText.isValid(raw, ROLE_MAX, allowNewline = false)

    fun isValidDescription(raw: String): Boolean = ResumeText.isValid(raw, DESCRIPTION_MAX, allowNewline = true)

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
}
