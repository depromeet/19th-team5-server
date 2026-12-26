package com.depromeet.core.global.web

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class WindowRateLimiterTest {
    private val clock = MovableClock()
    private val limiter =
        WindowRateLimiter(clock, listOf(RateLimit(2, Duration.ofMinutes(10)), RateLimit(3, Duration.ofDays(1))))

    @Test
    fun `짧은 창이 지나면 다시 받고 하루 창이 차면 하루가 지날 때까지 막는다`() {
        assertThat(limiter.tryAcquire("a")).isNull()
        assertThat(limiter.tryAcquire("a")).isNull()
        assertThat(limiter.tryAcquire("a")).isEqualTo(Duration.ofMinutes(10))

        clock.advance(Duration.ofMinutes(10))
        assertThat(limiter.tryAcquire("a")).isNull()
        assertThat(limiter.tryAcquire("a")).isEqualTo(Duration.ofDays(1).minusMinutes(10))

        clock.advance(Duration.ofDays(1).minusMinutes(10))
        assertThat(limiter.tryAcquire("a")).isNull()
    }

    @Test
    fun `키마다 따로 센다`() {
        repeat(2) { limiter.tryAcquire("a") }

        assertThat(limiter.tryAcquire("b")).isNull()
    }

    @Test
    fun `동시에 불러도 한도만큼만 통과한다`() {
        val pool = Executors.newFixedThreadPool(20)
        try {
            val passed = pool.invokeAll((1..100).map { Callable { limiter.tryAcquire("a") == null } }).count { it.get() }
            assertThat(passed).isEqualTo(2)
        } finally {
            pool.shutdownNow()
        }
    }

    private class MovableClock : Clock() {
        private var now = Instant.parse("2026-12-25T00:00:00Z")

        fun advance(duration: Duration) {
            now = now.plus(duration)
        }

        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }
}
