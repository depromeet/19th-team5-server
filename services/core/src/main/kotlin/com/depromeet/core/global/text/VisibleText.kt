package com.depromeet.core.global.text

import java.text.BreakIterator

/**
 * 글자 수와 제어 문자 검사. 서류(경험)와 면접방 제목이 같은 방식으로 센다 (ADR-0025).
 * 글자 수는 화면에 보이는 글자(확장 자소 클러스터)로 센다. 프론트 카운터(`Intl.Segmenter`)와 같은 숫자가 나온다.
 */
object VisibleText {
    /** 컬럼 크기(VARCHAR)는 글자 수 × 이 값이다. 보이는 글자 수가 맞아도 코드 포인트가 이보다 많으면 DB에 들어가지 않으므로 함께 막는다 */
    const val MAX_CODE_POINTS_PER_CHAR = 10

    fun countChars(raw: String): Int {
        val chars = BreakIterator.getCharacterInstance().apply { setText(raw) }
        var count = 0
        while (chars.next() != BreakIterator.DONE) count++
        return count
    }

    fun hasControlChar(
        raw: String,
        allowNewline: Boolean = false,
    ): Boolean = raw.any { Character.isISOControl(it) && !(allowNewline && it == '\n') }

    /** 글자 수가 [max] 이하이고 코드 포인트가 컬럼에 들어가는 크기인지 */
    fun fits(
        raw: String,
        max: Int,
    ): Boolean = raw.codePointCount(0, raw.length) <= max * MAX_CODE_POINTS_PER_CHAR && countChars(raw) <= max
}
