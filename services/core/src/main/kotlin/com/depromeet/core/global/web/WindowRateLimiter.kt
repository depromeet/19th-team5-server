package com.depromeet.core.global.web

import java.time.Clock
import java.time.Duration
import java.time.Instant

/** [window] 동안 [limit]번까지 받는다. 창은 그 키의 첫 요청부터 센다 */
data class RateLimit(
    val limit: Int,
    val window: Duration,
)

/**
 * 키별 고정 창 요청 제한. 상태는 메모리에만 있어 core를 다시 켜면 처음부터 센다 (ADR-0066).
 * 여러 창을 함께 보고, 하나라도 찼으면 어느 창에도 세지 않고 거절한다.
 */
class WindowRateLimiter(
    private val clock: Clock,
    private val limits: List<RateLimit>,
) {
    private class Counter(
        var startedAt: Instant,
        var count: Int,
    )

    private val counters = HashMap<String, List<Counter>>()
    private var purgedAt = Instant.EPOCH

    /** 받으면 null, 거절하면 다시 받을 수 있을 때까지 남은 시간 */
    @Synchronized
    fun tryAcquire(key: String): Duration? {
        val now = clock.instant()
        purge(now)
        val windows = counters.getOrPut(key) { limits.map { Counter(now, 0) } }
        var wait: Duration? = null
        limits.zip(windows).forEach { (limit, counter) ->
            val endsAt = counter.startedAt.plus(limit.window)
            if (!now.isBefore(endsAt)) {
                counter.startedAt = now
                counter.count = 0
            } else if (counter.count >= limit.limit) {
                val remaining = Duration.between(now, endsAt)
                if (wait == null || remaining > wait) wait = remaining
            }
        }
        if (wait == null) windows.forEach { it.count++ }
        return wait
    }

    @Synchronized
    fun reset() = counters.clear()

    /** 키가 많이 쌓이면 모든 창이 끝난 키를 지운다. 매 요청마다 전부 훑지 않도록 1분에 한 번만 한다 */
    private fun purge(now: Instant) {
        if (counters.size < PURGE_SIZE || now.isBefore(purgedAt.plus(PURGE_INTERVAL))) return
        purgedAt = now
        counters.values.removeIf { windows ->
            limits.zip(windows).all { (limit, counter) -> !now.isBefore(counter.startedAt.plus(limit.window)) }
        }
    }

    private companion object {
        const val PURGE_SIZE = 10_000
        val PURGE_INTERVAL: Duration = Duration.ofMinutes(1)
    }
}
