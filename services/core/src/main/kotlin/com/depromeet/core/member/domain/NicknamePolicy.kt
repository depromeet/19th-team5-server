package com.depromeet.core.member.domain

import java.text.BreakIterator

/**
 * 닉네임 규칙 (ADR-0025). 받은 값을 고치지 않고 그대로 검사한다.
 *
 * - 허용 목록에 있는 문자만 받는다. 목록 방식이라 보이지 않는 문자(U+3164, U+200B, U+202E 등)는 따로 막지 않아도 들어오지 못한다
 * - 공백은 글자 사이 1칸만. 앞뒤 공백은 지워 주지 않고 거절한다
 * - 글자 수는 화면에 보이는 글자(확장 자소 클러스터)로 센다. 프론트 카운터는 같은 방식(`Intl.Segmenter`)으로 센다
 * - ZWJ는 이모지를 몇 개든 이어 한 글자로 만들 수 있어서 글자 하나의 코드 포인트 수도 제한한다
 */
object NicknamePolicy {
    const val MAX_LENGTH = 6

    /** 가장 긴 표준 이모지(👩🏻‍❤️‍💋‍👨🏼)가 코드 포인트 10개다 */
    const val MAX_CODE_POINTS_PER_CHAR = 10

    private const val SPACE = ' '.code

    fun isValid(raw: String): Boolean {
        if (raw.isEmpty() || raw.first() == ' ' || raw.last() == ' ' || raw.contains("  ")) return false
        if (!raw.codePoints().allMatch { it == SPACE || isAllowed(it) }) return false

        val chars = BreakIterator.getCharacterInstance().apply { setText(raw) }
        var count = 0
        var start = chars.first()
        var end = chars.next()
        while (end != BreakIterator.DONE) {
            count++
            if (count > MAX_LENGTH || !isValidChar(raw.substring(start, end))) return false
            start = end
            end = chars.next()
        }
        return true
    }

    /**
     * 보이는 글자 하나. ZWJ, U+FE0F, 태그 문자 같은 이모지 구성 문자는 그 자체로는 보이지 않는다.
     * 이모지로 시작하는 글자 안에서만 받는다. 「노」 뒤에 붙여 보이지 않는 문자를 숨기지 못하게 한다.
     */
    private fun isValidChar(char: String): Boolean {
        val codePoints = char.codePoints().toArray()
        if (codePoints.size > MAX_CODE_POINTS_PER_CHAR) return false
        if (codePoints.none { it >= 0x80 && Character.isEmojiComponent(it) && !Character.isExtendedPictographic(it) }) return true
        val first = codePoints.first()
        return Character.isExtendedPictographic(first) || first in REGIONAL_INDICATORS || isKeycap(codePoints)
    }

    /** 1️⃣처럼 [0-9#*] + (U+FE0F) + U+20E3 */
    private fun isKeycap(codePoints: IntArray): Boolean {
        val base = codePoints.first().toChar()
        val rest = codePoints.drop(1)
        return (base.isDigit() || base == '#' || base == '*') && (rest == listOf(KEYCAP) || rest == listOf(VARIATION_EMOJI, KEYCAP))
    }

    private const val KEYCAP = 0x20E3
    private const val VARIATION_EMOJI = 0xFE0F

    /** 국기는 지역 표시 문자 두 개 */
    private val REGIONAL_INDICATORS = 0x1F1E6..0x1F1FF

    private fun isAllowed(codePoint: Int): Boolean =
        codePoint in HANGUL_SYLLABLES ||
            codePoint in HANGUL_COMPATIBILITY_JAMO ||
            codePoint in ASCII_PRINTABLE ||
            Character.isExtendedPictographic(codePoint) ||
            Character.isEmojiComponent(codePoint)

    /** 한글 완성형 가~힣 */
    private val HANGUL_SYLLABLES = 0xAC00..0xD7A3

    /** ㄱ~ㅣ. 바로 뒤의 U+3164(HANGUL FILLER)는 화면에 아무것도 안 보여서 뺀다 */
    private val HANGUL_COMPATIBILITY_JAMO = 0x3131..0x3163

    /** 영문, 숫자, 특수문자. 공백(U+0020)은 위에서 따로 다룬다 */
    private val ASCII_PRINTABLE = 0x21..0x7E
}
