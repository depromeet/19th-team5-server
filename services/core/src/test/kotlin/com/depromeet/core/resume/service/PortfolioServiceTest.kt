package com.depromeet.core.resume.service

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.auth.AuthService
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.resume.domain.PortfolioPolicy
import com.depromeet.core.resume.domain.PortfolioStatus
import com.depromeet.core.resume.storage.FakePortfolioStorage
import com.depromeet.core.resume.storage.FakePortfolioStorageConfig
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant

/** 시작·완료·목록·읽기 링크·삭제·탈퇴 흐름. 설계: docs/design/resume.md 「포트폴리오」 */
@Import(TestcontainersConfiguration::class, FakePortfolioStorageConfig::class)
@SpringBootTest
class PortfolioServiceTest {
    @Autowired lateinit var service: PortfolioService

    @Autowired lateinit var authService: AuthService

    @Autowired lateinit var storage: FakePortfolioStorage

    @Autowired lateinit var jdbc: JdbcTemplate

    private var memberId = 0L
    private var otherId = 0L

    private fun member(email: String): Long =
        jdbc.queryForObject(
            """
            INSERT INTO member (email, password_hash, role, status, created_at, updated_at)
            VALUES ('$email', '{bcrypt}hash', 'MEMBER', 'ACTIVE', now(), now()) RETURNING id
            """,
            Long::class.java,
        )!!

    @BeforeEach
    fun setUp() {
        storage.reset()
        jdbc.execute("TRUNCATE refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
        memberId = member("user@example.com")
        otherId = member("other@example.com")
    }

    private fun pdf(size: Int) = "%PDF-".toByteArray() + ByteArray(size - 5)

    private fun code(block: () -> Unit): ErrorCode? =
        runCatching(block).exceptionOrNull()?.let { (it as? BusinessException)?.errorCode ?: throw it }

    private fun rows(owner: Long = memberId): Int =
        jdbc.queryForObject("SELECT count(*) FROM portfolio WHERE member_id = ?", Int::class.java, owner)!!

    /** 완료 키와 업로드 키. 지울 때는 둘 다 지워진다 */
    private fun keys(vararg objectKeys: String): Array<String> =
        objectKeys.flatMap { listOf(it, PortfolioPolicy.uploadKey(it)) }.toTypedArray()

    /** 시작하고 객체를 올린 뒤 완료까지 */
    private fun uploaded(
        owner: Long = memberId,
        size: Int = 2000,
    ): Long {
        val started = service.start(owner, "이력서.pdf", size.toLong())
        storage.put(PortfolioPolicy.uploadKey(started.portfolio.objectKey), pdf(size))
        return service.complete(owner, started.portfolio.id!!).id!!
    }

    @Test
    fun `시작하면 PENDING 행이 생기고 업로드 URL을 돌려준다`() {
        val started = service.start(memberId, "내 이력서.pdf", 2048)

        assertThat(started.portfolio.status).isEqualTo(PortfolioStatus.PENDING)
        assertThat(started.portfolio.fileName).isEqualTo("내 이력서.pdf")
        assertThat(started.portfolio.objectKey).matches("portfolios/[0-9a-f-]{36}\\.pdf")
        assertThat(started.upload.method).isEqualTo("PUT")
        // 업로드 URL은 완료 키가 아니라 업로드 전용 키를 가리킨다
        assertThat(started.upload.url).contains(PortfolioPolicy.uploadKey(started.portfolio.objectKey))
        assertThat(started.upload.url).doesNotContain("/portfolios/")
        assertThat(rows()).isEqualTo(1)
    }

    @Test
    fun `틀린 입력은 행을 만들지 않는다`() {
        assertThat(code { service.start(memberId, "resume.docx", 100) }).isEqualTo(ErrorCode.INVALID_FILE_TYPE)
        assertThat(code { service.start(memberId, "  ", 100) }).isEqualTo(ErrorCode.INVALID_REQUEST)
        assertThat(code { service.start(memberId, "a\nb.pdf", 100) }).isEqualTo(ErrorCode.INVALID_REQUEST)
        assertThat(code { service.start(memberId, "a.pdf", 0) }).isEqualTo(ErrorCode.INVALID_REQUEST)
        assertThat(code { service.start(memberId, "a.pdf", -5) }).isEqualTo(ErrorCode.INVALID_REQUEST)
        assertThat(code { service.start(memberId, "a.pdf", 20L * 1024 * 1024 + 1) }).isEqualTo(ErrorCode.PORTFOLIO_TOO_LARGE)
        assertThat(rows()).isZero()
    }

    @Test
    fun `상한까지만 시작할 수 있고 하나를 지우면 다시 된다`() {
        val first = service.start(memberId, "a.pdf", 100).portfolio.id!!
        service.start(memberId, "b.pdf", 100)

        assertThat(code { service.start(memberId, "c.pdf", 100) }).isEqualTo(ErrorCode.PORTFOLIO_LIMIT_REACHED)
        assertThat(rows()).isEqualTo(2)

        service.delete(memberId, first)
        assertThat(code { service.start(memberId, "c.pdf", 100) }).isNull()
    }

    @Test
    fun `다른 회원의 개수는 세지 않는다`() {
        service.start(otherId, "a.pdf", 100)
        service.start(otherId, "b.pdf", 100)
        assertThat(code { service.start(memberId, "a.pdf", 100) }).isNull()
    }

    @Test
    fun `만료된 PENDING은 상한에 세지 않고 시작할 때 행과 객체가 정리된다`() {
        val old1 = service.start(memberId, "a.pdf", 100).portfolio
        val old2 = service.start(memberId, "b.pdf", 100).portfolio
        storage.put(PortfolioPolicy.uploadKey(old1.objectKey), pdf(100))
        jdbc.update("UPDATE portfolio SET expires_at = now() - interval '1 minute' WHERE member_id = ?", memberId)

        val fresh = service.start(memberId, "c.pdf", 100).portfolio

        assertThat(rows()).isEqualTo(1)
        assertThat(jdbc.queryForObject("SELECT id FROM portfolio WHERE member_id = ?", Long::class.java, memberId)).isEqualTo(fresh.id)
        assertThat(storage.deleted).containsExactlyInAnyOrder(*keys(old1.objectKey, old2.objectKey))
        assertThat(storage.objects).doesNotContainKey(PortfolioPolicy.uploadKey(old1.objectKey))
    }

    @Test
    fun `만료되지 않은 PENDING은 그대로 두고 상한에 센다`() {
        service.start(memberId, "a.pdf", 100)
        service.start(memberId, "b.pdf", 100)
        assertThat(code { service.start(memberId, "c.pdf", 100) }).isEqualTo(ErrorCode.PORTFOLIO_LIMIT_REACHED)
        assertThat(storage.deleted).isEmpty()
    }

    @Test
    fun `완료하면 COMPLETE가 되고 완료 시각이 생긴다`() {
        val started = service.start(memberId, "a.pdf", 3000)
        storage.put(PortfolioPolicy.uploadKey(started.portfolio.objectKey), pdf(3000))

        val done = service.complete(memberId, started.portfolio.id!!)

        assertThat(done.status).isEqualTo(PortfolioStatus.COMPLETE)
        assertThat(done.completedAt).isNotNull()
        assertThat(service.hasAny(memberId)).isTrue()
    }

    @Test
    fun `완료를 다시 눌러도 같은 결과이고 시각이 바뀌지 않는다`() {
        val id = uploaded()
        val first = service.list(memberId).single().completedAt

        val again = service.complete(memberId, id)

        assertThat(again.completedAt).isEqualTo(first)
        assertThat(rows()).isOne()
    }

    @Test
    fun `객체가 아직 없으면 409이고 PENDING으로 남아 다시 올릴 수 있다`() {
        val started = service.start(memberId, "a.pdf", 1000)
        val id = started.portfolio.id!!

        assertThat(code { service.complete(memberId, id) }).isEqualTo(ErrorCode.PORTFOLIO_UPLOAD_INCOMPLETE)
        assertThat(service.hasAny(memberId)).isFalse()

        storage.put(PortfolioPolicy.uploadKey(started.portfolio.objectKey), pdf(1000))
        assertThat(service.complete(memberId, id).status).isEqualTo(PortfolioStatus.COMPLETE)
    }

    @Test
    fun `완료하면 검증한 객체가 완료 키로 복사되고 업로드 키는 지워진다`() {
        val started = service.start(memberId, "a.pdf", 1000)
        val uploadKey = PortfolioPolicy.uploadKey(started.portfolio.objectKey)
        storage.put(uploadKey, pdf(1000))

        service.complete(memberId, started.portfolio.id!!)

        assertThat(storage.objects).containsKey(started.portfolio.objectKey)
        assertThat(storage.objects).doesNotContainKey(uploadKey)
        assertThat(storage.deleted).containsExactly(uploadKey)
    }

    @Test
    fun `완료한 뒤 같은 업로드 URL로 다시 올려도 읽는 객체는 바뀌지 않는다`() {
        val started = service.start(memberId, "a.pdf", 1000)
        val uploadKey = PortfolioPolicy.uploadKey(started.portfolio.objectKey)
        storage.put(uploadKey, pdf(1000))
        service.complete(memberId, started.portfolio.id!!)
        val verified = storage.objects.getValue(started.portfolio.objectKey).copyOf()

        storage.put(uploadKey, "<html>".toByteArray() + ByteArray(994)) // 같은 URL로 다시 PUT

        assertThat(storage.objects.getValue(started.portfolio.objectKey)).isEqualTo(verified)
        assertThat(service.fileLink(memberId, started.portfolio.id!!).url).contains(started.portfolio.objectKey)
    }

    @Test
    fun `검증과 복사 사이에 객체가 바뀌면 복사하지 않고 409이며 다시 완료할 수 있다`() {
        val started = service.start(memberId, "a.pdf", 1000)
        val uploadKey = PortfolioPolicy.uploadKey(started.portfolio.objectKey)
        storage.put(uploadKey, pdf(1000))
        storage.beforeCopy = {
            storage.put(uploadKey, "<html>".toByteArray() + ByteArray(994))
            storage.beforeCopy = null
        }

        assertThat(code { service.complete(memberId, started.portfolio.id!!) }).isEqualTo(ErrorCode.PORTFOLIO_UPLOAD_INCOMPLETE)
        assertThat(storage.objects).doesNotContainKey(started.portfolio.objectKey)
        assertThat(service.hasAny(memberId)).isFalse()

        // 다시 완료하면 바뀐 내용을 다시 검사하고, PDF가 아니므로 거절한다
        assertThat(code { service.complete(memberId, started.portfolio.id!!) }).isEqualTo(ErrorCode.INVALID_FILE_TYPE)
        assertThat(storage.objects).doesNotContainKey(started.portfolio.objectKey)
    }

    /** 이 요청이 객체를 보는 순간, 겹친 다른 요청이 완료를 끝낸 것처럼 만든다 */
    private fun anotherRequestCompletes(
        started: PortfolioStart,
        afterwards: (uploadKey: String, finalKey: String) -> Unit,
    ) {
        val uploadKey = PortfolioPolicy.uploadKey(started.portfolio.objectKey)
        storage.onCall = {
            storage.onCall = null
            storage.put(started.portfolio.objectKey, pdf(1000))
            jdbc.update("UPDATE portfolio SET status = 'COMPLETE', completed_at = now() WHERE id = ?", started.portfolio.id)
            afterwards(uploadKey, started.portfolio.objectKey)
        }
    }

    @Test
    fun `겹친 완료 요청이 먼저 끝나 업로드 키가 없어졌어도 완료된 결과를 돌려준다`() {
        val started = service.start(memberId, "a.pdf", 1000)
        anotherRequestCompletes(started) { upload, _ -> storage.objects.remove(upload) }

        assertThat(service.complete(memberId, started.portfolio.id!!).status).isEqualTo(PortfolioStatus.COMPLETE)
    }

    @Test
    fun `겹친 완료 요청이 먼저 끝난 뒤 가짜 파일이 올라와도 완료된 행과 객체를 지우지 않는다`() {
        val started = service.start(memberId, "a.pdf", 1000)
        val uploadKey = PortfolioPolicy.uploadKey(started.portfolio.objectKey)
        storage.put(uploadKey, pdf(1000))
        // 이 요청이 검사하는 순간에는 이미 다른 요청이 완료했고, 같은 URL로 가짜 파일이 다시 올라와 있다
        anotherRequestCompletes(started) { upload, _ -> storage.put(upload, "<html>".toByteArray() + ByteArray(994)) }

        assertThat(service.complete(memberId, started.portfolio.id!!).status).isEqualTo(PortfolioStatus.COMPLETE)
        assertThat(rows()).isOne()
        assertThat(storage.objects).containsKey(started.portfolio.objectKey)
        assertThat(storage.deleted).doesNotContain(started.portfolio.objectKey)
        assertThat(service.list(memberId)).hasSize(1)
    }

    @Test
    fun `크기가 선언과 다르면 객체와 행을 지우고 400`() {
        val started = service.start(memberId, "a.pdf", 1000)
        storage.put(PortfolioPolicy.uploadKey(started.portfolio.objectKey), pdf(1001))

        assertThat(code { service.complete(memberId, started.portfolio.id!!) }).isEqualTo(ErrorCode.INVALID_FILE_TYPE)
        assertThat(rows()).isZero()
        assertThat(storage.deleted).contains(PortfolioPolicy.uploadKey(started.portfolio.objectKey))
    }

    @Test
    fun `PDF가 아닌 내용이면 객체와 행을 지우고 400`() {
        val started = service.start(memberId, "a.pdf", 1000)
        storage.put(PortfolioPolicy.uploadKey(started.portfolio.objectKey), "<html>".toByteArray() + ByteArray(994))

        assertThat(code { service.complete(memberId, started.portfolio.id!!) }).isEqualTo(ErrorCode.INVALID_FILE_TYPE)
        assertThat(rows()).isZero()
        assertThat(storage.objects).doesNotContainKey(PortfolioPolicy.uploadKey(started.portfolio.objectKey))
    }

    @Test
    fun `남의 포트폴리오와 없는 포트폴리오는 같은 404`() {
        val mine = service.start(memberId, "a.pdf", 1000).portfolio.id!!

        assertThat(code { service.complete(otherId, mine) }).isEqualTo(ErrorCode.NOT_FOUND)
        assertThat(code { service.complete(memberId, mine + 999) }).isEqualTo(ErrorCode.NOT_FOUND)
        assertThat(code { service.delete(otherId, mine) }).isEqualTo(ErrorCode.NOT_FOUND)
        assertThat(code { service.fileLink(otherId, mine) }).isEqualTo(ErrorCode.NOT_FOUND)
        assertThat(rows()).isOne()
    }

    @Test
    fun `만료된 PENDING은 완료를 받지 않는다`() {
        val started = service.start(memberId, "a.pdf", 1000)
        storage.put(PortfolioPolicy.uploadKey(started.portfolio.objectKey), pdf(1000))
        jdbc.update("UPDATE portfolio SET expires_at = now() - interval '1 second'")

        assertThat(code { service.complete(memberId, started.portfolio.id!!) }).isEqualTo(ErrorCode.NOT_FOUND)
    }

    @Test
    fun `검사하는 사이 만료되면 완료로 바꾸지 않고 404이며 PENDING으로 남는다`() {
        val started = service.start(memberId, "a.pdf", 1000)
        storage.put(PortfolioPolicy.uploadKey(started.portfolio.objectKey), pdf(1000))
        // 만료 검사는 이미 지났고, 저장소를 보는 사이에 만료 시각이 지난다
        storage.onCall = {
            storage.onCall = null
            jdbc.update("UPDATE portfolio SET expires_at = now() - interval '1 second' WHERE id = ?", started.portfolio.id)
        }

        assertThat(code { service.complete(memberId, started.portfolio.id!!) }).isEqualTo(ErrorCode.NOT_FOUND)
        assertThat(
            jdbc.queryForObject("SELECT status FROM portfolio WHERE id = ?", String::class.java, started.portfolio.id),
        ).isEqualTo("PENDING")
        assertThat(service.hasAny(memberId)).isFalse()
    }

    @Test
    fun `복사한 뒤 다른 요청이 먼저 완료했으면 만료 조건과 상관없이 완료된 결과를 돌려준다`() {
        val started = service.start(memberId, "a.pdf", 1000)
        storage.put(PortfolioPolicy.uploadKey(started.portfolio.objectKey), pdf(1000))
        storage.beforeCopy = {
            storage.beforeCopy = null
            jdbc.update(
                "UPDATE portfolio SET status = 'COMPLETE', completed_at = now(), expires_at = now() - interval '1 second' WHERE id = ?",
                started.portfolio.id,
            )
        }

        assertThat(service.complete(memberId, started.portfolio.id!!).status).isEqualTo(PortfolioStatus.COMPLETE)
        assertThat(service.list(memberId)).hasSize(1)
    }

    @Test
    fun `목록은 완료된 것만 나중에 올린 것 먼저`() {
        val first = uploaded()
        service.start(memberId, "pending.pdf", 100)
        assertThat(service.list(memberId).map { it.id }).containsExactly(first)
        assertThat(service.list(otherId)).isEmpty()
    }

    @Test
    fun `면접관 링크는 평가 마감을 넘지 않고 마감 정각에는 발급하지 않는다`() {
        uploaded()
        val portfolio = service.list(memberId).single()
        val now = Instant.now()
        val deadline = now.plusSeconds(10)
        val link = checkNotNull(service.fileLinkOf(portfolio, deadline))
        assertThat(link.expiresAt).isAfter(now).isBeforeOrEqualTo(deadline)
        assertThat(service.fileLinkOf(portfolio, now)).isNull()
    }

    @Test
    fun `읽기 링크는 완료된 것에만 나온다`() {
        val pending = service.start(memberId, "p.pdf", 100).portfolio.id!!
        val complete = uploaded()

        assertThat(code { service.fileLink(memberId, pending) }).isEqualTo(ErrorCode.NOT_FOUND)
        assertThat(service.fileLink(memberId, complete).url).contains("http://fake/download/portfolios/")
    }

    @Test
    fun `삭제하면 행과 객체가 사라지고 업로드 중인 것도 지울 수 있다`() {
        val done = uploaded()
        val pending = service.start(memberId, "p.pdf", 100).portfolio
        val doneKey = jdbc.queryForObject("SELECT object_key FROM portfolio WHERE id = ?", String::class.java, done)!!

        service.delete(memberId, done)
        service.delete(memberId, pending.id!!)

        assertThat(rows()).isZero()
        assertThat(storage.deleted).contains(*keys(doneKey, pending.objectKey))
    }

    @Test
    fun `탈퇴하면 행이 모두 지워지고 커밋 뒤 객체도 지워진다`() {
        val done = uploaded()
        val pending = service.start(memberId, "p.pdf", 100).portfolio
        val doneKey = jdbc.queryForObject("SELECT object_key FROM portfolio WHERE id = ?", String::class.java, done)!!
        val otherPortfolio = service.start(otherId, "o.pdf", 100).portfolio

        authService.withdraw(memberId)

        assertThat(rows()).isZero()
        // 완료 때 지운 업로드 키가 목록에 이미 있을 수 있어 포함 여부로 본다
        assertThat(storage.deleted).contains(*keys(doneKey, pending.objectKey))
        assertThat(rows(otherId)).isOne()
        assertThat(storage.deleted).doesNotContain(*keys(otherPortfolio.objectKey))
    }

    @Test
    fun `예약 자격에는 완료된 것만 센다`() {
        service.start(memberId, "p.pdf", 100)
        assertThat(service.hasAny(memberId)).isFalse()
        uploaded(otherId)
        assertThat(service.hasAny(otherId)).isTrue()
    }

    @Test
    fun `탈퇴한 회원은 시작도 401`() {
        jdbc.update("UPDATE member SET status = 'WITHDRAWN', email = NULL, password_hash = NULL WHERE id = ?", memberId)
        assertThatThrownBy { service.start(memberId, "a.pdf", 100) }.extracting("errorCode").isEqualTo(ErrorCode.INVALID_TOKEN)
        assertThat(rows()).isZero()
    }
}
