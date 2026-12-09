package com.depromeet.core.resume.domain

import com.depromeet.core.global.text.VisibleText

/**
 * 서류의 글자 칸(경험·경력의 제목·역할·내용, 자기소개서의 제목·본문)이 같이 쓰는 입력 규칙 (docs/design/resume.md 「입력 규칙」).
 * 받은 값을 고치지 않고 그대로 검사한다.
 *
 * - 글자 수는 화면에 보이는 글자(확장 자소 클러스터)로 센다. 프론트 카운터(`Intl.Segmenter`)와 같은 숫자가 나온다 (ADR-0025와 같은 방식)
 * - 공백만 있으면 빈 값으로 보고 거절한다. 앞뒤 공백은 지우지 않고 그대로 둔다
 * - 제어 문자는 거절한다. [allowNewline]이면 줄바꿈 `\n`만 받는다
 * - 그림 이모지는 거절한다. 글자 모양 기호(★ ▶ ✔ ©)는 받는다
 */
object ResumeText {
    fun isValid(
        raw: String,
        max: Int,
        allowNewline: Boolean,
    ): Boolean {
        if (raw.isBlank()) return false
        if (VisibleText.hasControlChar(raw, allowNewline)) return false
        if (raw.codePoints().anyMatch(::isEmoji)) return false
        return VisibleText.fits(raw, max)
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
}
