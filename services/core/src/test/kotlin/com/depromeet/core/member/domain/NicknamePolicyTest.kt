package com.depromeet.core.member.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** 규칙: docs/design/member.md 「온보딩」, ADR-0025 */
class NicknamePolicyTest {
    @ParameterizedTest
    @ValueSource(
        strings = [
            "노을", "차분한 수달", "a", "Abc123", "가나다라마바",
            "ㅋㅋ", "노을!", "<b>",
            "수달🦦", "👍🏽", "🇰🇷", "❤️", "1️⃣", "👩🏻‍❤️‍💋‍👨🏼",
            // 보이는 글자 6자 (가족 이모지 하나가 코드 포인트 5개)
            "👨‍👩‍👧👨‍👩‍👧👨‍👩‍👧👨‍👩‍👧👨‍👩‍👧👨‍👩‍👧",
        ],
    )
    fun `규칙에 맞으면 통과`(raw: String) {
        assertThat(NicknamePolicy.isValid(raw)).isTrue()
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "", "   ",
            // 앞뒤 공백은 지워 주지 않고 거절한다
            "  노을  ", " 노을", "노을 ",
            // 7자
            "가나다라마바사", "👨‍👩‍👧👨‍👩‍👧👨‍👩‍👧👨‍👩‍👧👨‍👩‍👧👨‍👩‍👧👨‍👩‍👧",
            // 연속 공백, 일반 공백이 아닌 공백
            "차분한  수달", "노\t을", "노\n을", "노　을", "노 을",
            // 보이지 않는 문자: 빈 글자, 제로폭 공백, 방향 바꾸기, 제어 문자
            "ㅤ", "노ㅤ을", "노​을", "노‮을", "노\u0000을",
            // 목록 밖 문자: 결합 문자, 한자, 옛 자모(분해형 한)
            "á", "日本", "한",
            // 사람 8명을 ZWJ로 이은 것: 보이는 글자 1자지만 코드 포인트 15개
            "👨‍👨‍👨‍👨‍👨‍👨‍👨‍👨",
            // 이모지 구성 문자가 이모지가 아닌 글자에 붙음: ZWJ, 이모지 표시용 U+FE0F, 보이지 않는 태그 문자(U+E0061), 키캡
            "노‍을", "노️", "노󠁡", "노⃣",
        ],
    )
    fun `규칙에 어긋나면 거절`(raw: String) {
        assertThat(NicknamePolicy.isValid(raw)).isFalse()
    }
}
