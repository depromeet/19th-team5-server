package com.depromeet.core.resume.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

/** 규칙: docs/design/resume.md 「포트폴리오」 */
class PortfolioPolicyTest {
    @ParameterizedTest
    @ValueSource(strings = ["이력서.pdf", "resume.PDF", "Resume.Pdf", "a.b.pdf", "포트폴리오 😀.pdf", " 앞 공백.pdf"])
    fun `pdf 확장자인 이름은 받는다`(name: String) {
        assertThat(PortfolioPolicy.isValidFileName(name)).isTrue()
    }

    @ParameterizedTest
    @ValueSource(strings = ["", " ", ".pdf", "resume", "resume.docx", "resume.pdf.exe", "resume.pdfx", "pdf", "뒤 공백.pdf "])
    fun `pdf가 아니거나 이름이 없으면 거절`(name: String) {
        assertThat(PortfolioPolicy.isValidFileName(name)).isFalse()
    }

    @ParameterizedTest
    @ValueSource(strings = ["a\nb.pdf", "a\r\nb.pdf", "a\tb.pdf", "a\u0000b.pdf", "a\u007fb.pdf"])
    fun `제어 문자가 있으면 거절`(name: String) {
        assertThat(PortfolioPolicy.isValidFileName(name)).isFalse()
    }

    @Test
    fun `이름은 코드 포인트 255개까지`() {
        assertThat(PortfolioPolicy.isValidFileName("가".repeat(251) + ".pdf")).isTrue()
        assertThat(PortfolioPolicy.isValidFileName("가".repeat(252) + ".pdf")).isFalse()
        // 이모지는 UTF-16으로 2칸이지만 코드 포인트로는 1개다. DB 컬럼도 문자 단위로 센다
        assertThat(PortfolioPolicy.isValidFileName("😀".repeat(251) + ".pdf")).isTrue()
    }

    @Test
    fun `크기는 1바이트부터 상한까지`() {
        val max = 20L * 1024 * 1024
        assertThat(PortfolioPolicy.isValidSize(0, max)).isFalse()
        assertThat(PortfolioPolicy.isValidSize(-1, max)).isFalse()
        assertThat(PortfolioPolicy.isValidSize(1, max)).isTrue()
        assertThat(PortfolioPolicy.isValidSize(max, max)).isTrue()
        assertThat(PortfolioPolicy.isValidSize(max + 1, max)).isFalse()
    }

    @Test
    fun `객체 키는 회원 ID와 UUID뿐이고 매번 다르다`() {
        val id = UUID.fromString("123e4567-e89b-12d3-a456-426614174000")
        assertThat(PortfolioPolicy.objectKey(7, id)).isEqualTo("portfolios/7/123e4567-e89b-12d3-a456-426614174000.pdf")
        assertThat(PortfolioPolicy.objectKey(7)).isNotEqualTo(PortfolioPolicy.objectKey(7))
    }
}
