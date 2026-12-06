package com.depromeet.core.resume.service

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.auth.AuthService
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.resume.domain.ExperienceContent
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.time.YearMonth
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * 서류 쓰기가 회원 행을 FOR SHARE로 잠그는지 실제 DB로 확인한다 (ADR-0035).
 * 다른 연결이 회원 행을 잡은 채 서비스를 부르고, 서비스가 기다리는지를 pg_stat_activity로 본다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class ExperienceServiceLockTest {
    @Autowired
    lateinit var service: ExperienceService

    @Autowired
    lateinit var authService: AuthService

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var dataSource: DataSource

    private var memberId: Long = 0

    @BeforeEach
    fun setUp() {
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

    @Test
    fun `탈퇴가 회원 행을 잡은 사이 등록이 오면 기다렸다가 401이고 경험이 남지 않는다`() {
        val result =
            whileMemberLocked(
                lock = "FOR UPDATE",
                change = "UPDATE member SET status = 'WITHDRAWN', email = NULL, password_hash = NULL WHERE id = $memberId",
            ) { runCatching { service.create(memberId, content()) } }

        assertThat(result.exceptionOrNull())
            .isInstanceOf(BusinessException::class.java)
            .extracting("errorCode")
            .isEqualTo(ErrorCode.INVALID_TOKEN)
        assertThat(experienceCount()).isZero()
    }

    @Test
    fun `다른 서류 쓰기가 FOR SHARE로 잡고 있어도 등록은 기다리지 않는다`() {
        // 등록이 FOR UPDATE로 잠갔다면 여기서 rollback 전까지 끝나지 않는다
        val pool = Executors.newSingleThreadExecutor()
        try {
            dataSource.connection.use { conn ->
                conn.autoCommit = false
                conn.createStatement().use { it.execute("SELECT id FROM member WHERE id = $memberId FOR SHARE") }
                pool.submit(Callable { service.create(memberId, content()) }).get(5, TimeUnit.SECONDS)
                conn.rollback()
            }
        } finally {
            pool.shutdownNow()
        }
        assertThat(experienceCount()).isOne()
    }

    @Test
    fun `탈퇴한 회원은 수정과 삭제도 401`() {
        val id = service.create(memberId, content()).id!!
        jdbc.update("UPDATE member SET status = 'WITHDRAWN', email = NULL, password_hash = NULL WHERE id = ?", memberId)

        assertThatThrownBy { service.update(memberId, id, ExperiencePatch(title = "새 제목")) }
            .extracting("errorCode")
            .isEqualTo(ErrorCode.INVALID_TOKEN)
        assertThatThrownBy { service.delete(memberId, id) }
            .extracting("errorCode")
            .isEqualTo(ErrorCode.INVALID_TOKEN)
    }

    @Test
    fun `탈퇴하면 그 회원의 경험이 같은 트랜잭션에서 지워진다`() {
        service.create(memberId, content())
        service.create(memberId, content())

        authService.withdraw(memberId)

        assertThat(experienceCount()).isZero()
    }

    @Test
    fun `등록이 회원 행을 잡은 사이 탈퇴가 오면 등록 커밋 뒤 그 경험까지 지운다`() {
        // 등록 쪽을 흉내 낸 연결이 FOR SHARE를 잡고 경험을 넣은 채 기다린다
        val pool = Executors.newSingleThreadExecutor()
        try {
            dataSource.connection.use { conn ->
                conn.autoCommit = false
                conn.createStatement().use {
                    it.execute("SELECT id FROM member WHERE id = $memberId FOR SHARE")
                    it.executeUpdate(
                        "INSERT INTO experience (member_id, title, role, description, start_month, created_at, updated_at) " +
                            "VALUES ($memberId, 't', 'r', 'd', DATE '2024-03-01', now(), now())",
                    )
                }
                val withdrawal = pool.submit { authService.withdraw(memberId) }
                awaitLockWaiter()
                assertThat(withdrawal.isDone).describedAs("탈퇴가 등록의 FOR SHARE에서 기다려야 한다").isFalse()
                conn.commit()
                withdrawal.get(10, TimeUnit.SECONDS)
            }
        } finally {
            pool.shutdownNow()
        }
        assertThat(experienceCount()).isZero()
    }

    private fun content() = ExperienceContent("서비스 개선", "기획·개발", "온보딩을 개선했다", YearMonth.of(2024, 3), null)

    private fun experienceCount(): Int = jdbc.queryForObject("SELECT count(*) FROM experience", Int::class.java)!!

    private fun <T> whileMemberLocked(
        lock: String,
        change: String,
        request: () -> T,
    ): T =
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            conn.createStatement().use { it.execute("SELECT id FROM member WHERE id = $memberId $lock") }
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
