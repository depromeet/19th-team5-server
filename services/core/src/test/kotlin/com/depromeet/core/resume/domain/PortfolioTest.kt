package com.depromeet.core.resume.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

class PortfolioTest {
    private val now = Instant.parse("2026-12-10T00:00:00Z")

    private fun pending() = Portfolio(7, "이력.pdf", 1024, "portfolios/7/a.pdf", now, Duration.ofMinutes(15))

    @Test
    fun `시작하면 PENDING이고 만료 시각은 설정한 시간 뒤다`() {
        val p = pending()
        assertThat(p.status).isEqualTo(PortfolioStatus.PENDING)
        assertThat(p.isComplete).isFalse()
        assertThat(p.completedAt).isNull()
        assertThat(p.expiresAt).isEqualTo(now.plus(Duration.ofMinutes(15)))
    }

    @Test
    fun `만료 시각이 되면 PENDING은 정리 대상이다`() {
        val p = pending()
        assertThat(p.isExpiredPending(now.plus(Duration.ofMinutes(15)).minusSeconds(1))).isFalse()
        assertThat(p.isExpiredPending(now.plus(Duration.ofMinutes(15)))).isTrue()
    }

    @Test
    fun `완료하면 COMPLETE이고 완료 시각이 생기며 만료 대상이 아니다`() {
        val p = pending()
        p.complete(now.plusSeconds(60))
        assertThat(p.status).isEqualTo(PortfolioStatus.COMPLETE)
        assertThat(p.completedAt).isEqualTo(now.plusSeconds(60))
        assertThat(p.isExpiredPending(now.plus(Duration.ofDays(30)))).isFalse()
    }

    @Test
    fun `완료를 다시 해도 처음 시각을 유지한다`() {
        val p = pending()
        p.complete(now.plusSeconds(60))
        p.complete(now.plusSeconds(120))
        assertThat(p.completedAt).isEqualTo(now.plusSeconds(60))
    }
}
