package com.depromeet.core.auth

import com.depromeet.core.TEST_PRIVACY_VERSION
import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.auth.token.RefreshTokenIssuer
import com.depromeet.core.member.repository.MemberRepository
import com.depromeet.core.member.service.MemberService
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 실험: 로그인의 토큰 발급 트랜잭션에서 회원 행을 잠그면(`SELECT ... FOR UPDATE`) 얼마나 느려지는지 잰다.
 * 결과와 해석은 docs/experiments/2026-12-01-auth-login-lock-cost.md
 * 통과·실패를 가리는 테스트가 아니라 숫자를 재서 build/lock-experiment/에 남긴다(git 밖). 환경 변수가 없으면 건너뛴다.
 *
 * 실행: LOCK_EXPERIMENT=true ./gradlew test --tests '*LoginLockCostExperimentTest' --rerun
 *
 * - 잠금 없음: 지금 코드. 트랜잭션 안에서 묶음과 첫 토큰을 INSERT한다
 * - 잠금 있음: 같은 트랜잭션 맨 앞에서 회원 행을 FOR UPDATE로 읽는다 (고치는 방법 A)
 * 비교 기준으로 BCrypt 확인(authenticate)의 시간도 잰다. 로그인 전체 = BCrypt + 발급 트랜잭션이다.
 */
@EnabledIfEnvironmentVariable(named = "LOCK_EXPERIMENT", matches = "true")
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class LoginLockCostExperimentTest {
    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var memberService: MemberService

    @Autowired
    lateinit var memberRepository: MemberRepository

    @Autowired
    lateinit var refreshTokenIssuer: RefreshTokenIssuer

    @Autowired
    lateinit var transactionManager: PlatformTransactionManager

    private val tx by lazy { TransactionTemplate(transactionManager) }
    private val out = StringBuilder()

    @Test
    fun run() {
        jdbc.execute("TRUNCATE refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
        val ids = (0 until THREADS).map { memberService.signup("u$it@example.com", PASSWORD, TEST_PRIVACY_VERSION).id!! }

        // 1. 기준: BCrypt 확인
        repeat(20) { memberService.authenticate("u0@example.com", PASSWORD) }
        record("authenticate (BCrypt cost 10)", (1..BCRYPT_RUNS).map { time { memberService.authenticate("u0@example.com", PASSWORD) } })

        // 2. 순차: 한 번에 하나씩. 잠금 없음과 있음을 번갈아 돌려 시간에 따른 차이를 고르게 한다
        repeat(WARMUP) {
            noLock(ids[0])
            withLock(ids[0])
        }
        val a = mutableListOf<Long>()
        val b = mutableListOf<Long>()
        repeat(SEQUENTIAL_RUNS) { i ->
            if (i % 2 == 0) {
                a += time { noLock(ids[0]) }
                b += time { withLock(ids[0]) }
            } else {
                b += time { withLock(ids[0]) }
                a += time { noLock(ids[0]) }
            }
        }
        record("순차, 잠금 없음", a)
        record("순차, 잠금 있음", b)

        // 3. 동시: 스레드 THREADS개가 동시에 발급한다. 같은 회원이면 잠금끼리 줄을 선다
        concurrent("동시 ${THREADS}스레드, 같은 회원, 잠금 없음") { noLock(ids[0]) }
        concurrent("동시 ${THREADS}스레드, 같은 회원, 잠금 있음") { withLock(ids[0]) }
        concurrent("동시 ${THREADS}스레드, 다른 회원, 잠금 없음") { t -> noLock(ids[t]) }
        concurrent("동시 ${THREADS}스레드, 다른 회원, 잠금 있음") { t -> withLock(ids[t]) }

        File("build/lock-experiment").mkdirs()
        File("build/lock-experiment/result.txt").writeText(out.toString())
        println(out)
    }

    private fun noLock(memberId: Long) {
        tx.executeWithoutResult { refreshTokenIssuer.issueNewFamily(memberId) }
    }

    private fun withLock(memberId: Long) {
        tx.executeWithoutResult {
            checkNotNull(memberRepository.findByIdForUpdate(memberId))
            refreshTokenIssuer.issueNewFamily(memberId)
        }
    }

    private fun concurrent(
        label: String,
        op: (Int) -> Unit,
    ) {
        val pool = Executors.newFixedThreadPool(THREADS)
        repeat(WARMUP / THREADS) { t -> op(t % THREADS) }
        val latencies = Collections.synchronizedList(mutableListOf<Long>())
        val start = CountDownLatch(1)
        repeat(THREADS) { t ->
            pool.submit {
                start.await()
                repeat(PER_THREAD) { latencies += time { op(t) } }
            }
        }
        val began = System.nanoTime()
        start.countDown()
        pool.shutdown()
        check(pool.awaitTermination(5, TimeUnit.MINUTES))
        val wallMs = (System.nanoTime() - began) / 1e6
        record(label, latencies.toList(), extra = "  처리량 %.0f건/초".format(latencies.size / (wallMs / 1000)))
    }

    private inline fun time(block: () -> Unit): Long {
        val t = System.nanoTime()
        block()
        return System.nanoTime() - t
    }

    private fun record(
        label: String,
        nanos: List<Long>,
        extra: String = "",
    ) {
        val sorted = nanos.sorted()

        fun ms(n: Double) = "%.2f".format(n / 1e6)

        fun pct(p: Double) = sorted[((sorted.size - 1) * p).toInt()].toDouble()
        out.appendLine(
            "%-40s n=%-5d 평균 %sms  p50 %sms  p99 %sms  최대 %sms%s".format(
                label,
                sorted.size,
                ms(sorted.average()),
                ms(pct(0.5)),
                ms(pct(0.99)),
                ms(sorted.last().toDouble()),
                extra,
            ),
        )
    }

    companion object {
        private const val PASSWORD = "password123!"
        private const val THREADS = 8
        private const val WARMUP = 400
        private const val BCRYPT_RUNS = 100
        private const val SEQUENTIAL_RUNS = 2000
        private const val PER_THREAD = 250
    }
}
