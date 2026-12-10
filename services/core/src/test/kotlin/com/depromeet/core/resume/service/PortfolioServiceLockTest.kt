package com.depromeet.core.resume.service

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.auth.AuthService
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.resume.domain.PortfolioPolicy
import com.depromeet.core.resume.storage.FakePortfolioStorage
import com.depromeet.core.resume.storage.FakePortfolioStorageConfig
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * 포트폴리오 쓰기의 회원 행 잠금을 실제 DB로 확인한다 (ADR-0035, ADR-0043).
 * 시작은 FOR UPDATE, 완료·삭제는 FOR SHARE이고, 저장소 호출은 잠금 밖이다.
 */
@Import(TestcontainersConfiguration::class, FakePortfolioStorageConfig::class)
@SpringBootTest
class PortfolioServiceLockTest {
    @Autowired lateinit var service: PortfolioService

    @Autowired lateinit var authService: AuthService

    @Autowired lateinit var storage: FakePortfolioStorage

    @Autowired lateinit var jdbc: JdbcTemplate

    @Autowired lateinit var dataSource: DataSource

    private var memberId = 0L

    @BeforeEach
    fun setUp() {
        storage.reset()
        jdbc.execute("TRUNCATE refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
        memberId =
            jdbc.queryForObject(
                """
                INSERT INTO member (email, password_hash, role, status, created_at, updated_at)
                VALUES ('user@example.com', '{bcrypt}hash', 'MEMBER', 'ACTIVE', now(), now()) RETURNING id
                """,
                Long::class.java,
            )!!
    }

    private fun rows(): Int = jdbc.queryForObject("SELECT count(*) FROM portfolio", Int::class.java)!!

    @Test
    fun `동시에 시작해도 상한을 넘지 않는다`() {
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        try {
            val futures =
                (1..threads).map { n ->
                    pool.submit(
                        Callable {
                            ready.countDown()
                            go.await()
                            runCatching { service.start(memberId, "f$n.pdf", 1000) }
                        },
                    )
                }
            ready.await()
            go.countDown()
            val results = futures.map { it.get(30, TimeUnit.SECONDS) }

            assertThat(results.count { it.isSuccess }).isEqualTo(2)
            assertThat(results.filter { it.isFailure }.map { (it.exceptionOrNull() as BusinessException).errorCode })
                .containsOnly(ErrorCode.PORTFOLIO_LIMIT_REACHED)
            assertThat(rows()).isEqualTo(2)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `다른 서류 쓰기가 FOR SHARE로 잡고 있으면 시작은 기다린다 (FOR UPDATE)`() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            dataSource.connection.use { conn ->
                conn.autoCommit = false
                conn.createStatement().use { it.execute("SELECT id FROM member WHERE id = $memberId FOR SHARE") }
                val future = pool.submit(Callable { service.start(memberId, "a.pdf", 1000) })
                awaitLockWaiter()
                assertThat(future.isDone).describedAs("시작은 FOR UPDATE라 FOR SHARE가 풀릴 때까지 기다린다").isFalse()
                conn.commit()
                future.get(10, TimeUnit.SECONDS)
            }
        } finally {
            pool.shutdownNow()
        }
        assertThat(rows()).isOne()
    }

    @Test
    fun `완료와 삭제는 FOR SHARE라 다른 서류 쓰기를 기다리지 않는다`() {
        val started = service.start(memberId, "a.pdf", 1000)
        storage.put(PortfolioPolicy.uploadKey(started.portfolio.objectKey), "%PDF-".toByteArray() + ByteArray(995))
        val pool = Executors.newSingleThreadExecutor()
        try {
            dataSource.connection.use { conn ->
                conn.autoCommit = false
                conn.createStatement().use { it.execute("SELECT id FROM member WHERE id = $memberId FOR SHARE") }
                pool.submit(Callable { service.complete(memberId, started.portfolio.id!!) }).get(5, TimeUnit.SECONDS)
                pool.submit(Callable { service.delete(memberId, started.portfolio.id!!) }).get(5, TimeUnit.SECONDS)
                conn.rollback()
            }
        } finally {
            pool.shutdownNow()
        }
        assertThat(rows()).isZero()
    }

    @Test
    fun `탈퇴가 회원 행을 잡은 사이 시작이 오면 기다렸다가 401이고 행이 남지 않는다`() {
        val result =
            whileMemberLocked(
                "UPDATE member SET status = 'WITHDRAWN', email = NULL, password_hash = NULL WHERE id = $memberId",
            ) { runCatching { service.start(memberId, "a.pdf", 1000) } }

        assertThat((result.exceptionOrNull() as BusinessException).errorCode).isEqualTo(ErrorCode.INVALID_TOKEN)
        assertThat(rows()).isZero()
    }

    @Test
    fun `시작이 회원 행을 잡은 사이 탈퇴가 오면 시작 커밋 뒤 그 행까지 지운다`() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            dataSource.connection.use { conn ->
                conn.autoCommit = false
                conn.createStatement().use {
                    it.execute("SELECT id FROM member WHERE id = $memberId FOR SHARE")
                    it.executeUpdate(
                        "INSERT INTO portfolio (member_id, file_name, size_bytes, object_key, status, expires_at, created_at) " +
                            "VALUES ($memberId, 'a.pdf', 10, 'portfolios/$memberId/x.pdf', 'PENDING', now() + interval '15 minutes', now())",
                    )
                }
                val withdrawal = pool.submit { authService.withdraw(memberId) }
                awaitLockWaiter()
                assertThat(withdrawal.isDone).describedAs("탈퇴가 FOR SHARE에서 기다려야 한다").isFalse()
                conn.commit()
                withdrawal.get(10, TimeUnit.SECONDS)
            }
        } finally {
            pool.shutdownNow()
        }
        assertThat(rows()).isZero()
        assertThat(storage.deleted).contains("portfolios/$memberId/x.pdf")
    }

    @Test
    fun `저장소를 부르는 동안 회원 행과 포트폴리오 행이 잠겨 있지 않다`() {
        val started = service.start(memberId, "a.pdf", 1000)
        storage.put(PortfolioPolicy.uploadKey(started.portfolio.objectKey), "%PDF-".toByteArray() + ByteArray(995))
        val observed = mutableListOf<String>()
        storage.onCall = {
            // 다른 연결이 NOWAIT로 잡을 수 있어야 한다. 잠겨 있으면 즉시 예외가 난다
            dataSource.connection.use { conn ->
                conn.autoCommit = false
                conn.createStatement().use {
                    it.execute("SELECT id FROM member WHERE id = $memberId FOR UPDATE NOWAIT")
                    it.execute("SELECT id FROM portfolio WHERE member_id = $memberId FOR UPDATE NOWAIT")
                }
                conn.rollback()
            }
            observed += "free"
        }

        service.complete(memberId, started.portfolio.id!!)
        service.fileLink(memberId, started.portfolio.id!!)
        service.start(memberId, "b.pdf", 1000)
        service.delete(memberId, started.portfolio.id!!)

        // complete(inspect), fileLink(presignDownload), start(presignUpload), delete 뒤 객체 삭제는 onCall이 없다
        assertThat(observed).hasSize(3)
    }

    private fun <T> whileMemberLocked(
        change: String,
        request: () -> T,
    ): T =
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            conn.createStatement().use { it.execute("SELECT id FROM member WHERE id = $memberId FOR UPDATE") }
            val pool = Executors.newSingleThreadExecutor()
            try {
                val future = pool.submit(Callable { request() })
                awaitLockWaiter()
                assertThat(future.isDone).describedAs("요청이 잠금에서 기다려야 경합이 재현된다").isFalse()
                conn.createStatement().use { it.executeUpdate(change) }
                conn.commit()
                try {
                    future.get(10, TimeUnit.SECONDS)
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                }
            } finally {
                pool.shutdownNow()
            }
        }

    private fun awaitLockWaiter() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'", Int::class.java)!! == 0) {
            check(System.nanoTime() < deadline) { "요청이 10초 안에 잠금에 닿지 않았다" }
            Thread.sleep(20)
        }
    }
}
