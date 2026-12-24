package com.depromeet.core.admin

import com.depromeet.core.auth.AuthService
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.lobby.service.AdminChatService
import com.depromeet.core.reservation.service.AdminReservationService
import com.depromeet.core.reservation.service.TicketAdjustType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** 운영자 작업끼리, 또는 탈퇴와 겹치는 경우 (docs/design/admin.md 「잠금」) */
class AdminConcurrencyTest : AdminApiTestBase() {
    @Autowired
    lateinit var adminChatService: AdminChatService

    @Autowired
    lateinit var adminReservationService: AdminReservationService

    @Autowired
    lateinit var authService: AuthService

    @Autowired
    lateinit var transactionManager: PlatformTransactionManager

    @Test
    fun `탈퇴가 진행 중인 작성자의 메시지를 지우면 탈퇴를 기다렸다가 사유를 저장하지 않는다`() {
        val sender = member("작성자")
        val message = chatMessage(sender, "지울 말")
        val adminId = adminId

        val deletion =
            whileUncommitted({ authService.withdraw(sender) }) {
                adminChatService.delete(adminId, message, "욕설")
            }

        assertThat(deletion.isSuccess).isTrue()
        assertThat(longOf("SELECT count(*) FROM audit_log WHERE reason IS NULL")).isOne()
    }

    @Test
    fun `같은 회원의 면접권을 동시에 회수하면 하나만 되고 잔액이 0보다 작아지지 않는다`() {
        val member = member("회원")
        val adminId = adminId
        val revoke = { adminReservationService.adjustTickets(adminId, member, UUID.randomUUID(), TicketAdjustType.REVOKE, 2, "회수") }

        val second = whileUncommitted(revoke, revoke)

        assertThat(second.exceptionOrNull()).isInstanceOf(BusinessException::class.java)
        assertThat(balanceOf(member)).isZero()
    }

    @Test
    fun `다른 회원에게 같은 requestId를 동시에 쓰면 뒤의 작업을 되돌린다`() {
        val requestId = UUID.randomUUID()
        val first = member("먼저")
        val second = member("나중")
        val adminId = adminId

        val result =
            whileUncommitted({ adminReservationService.adjustTickets(adminId, first, requestId, TicketAdjustType.GRANT, 1, "지급") }) {
                adminReservationService.adjustTickets(adminId, second, requestId, TicketAdjustType.GRANT, 1, "지급")
            }

        assertThat(result.exceptionOrNull()).isInstanceOf(BusinessException::class.java)
        assertThat(balanceOf(first)).isEqualTo(3)
        assertThat(balanceOf(second)).isEqualTo(2)
    }

    /** [first]를 끝내고 커밋하기 전에 다른 연결에서 [second]를 시작한다. [second]가 잠금을 기다리는 것을 본 뒤 커밋한다 */
    private fun whileUncommitted(
        first: () -> Unit,
        second: () -> Unit,
    ): Result<Unit> {
        val executor = Executors.newSingleThreadExecutor()
        try {
            lateinit var future: Future<Result<Unit>>
            TransactionTemplate(transactionManager).executeWithoutResult {
                first()
                // JPA가 미룬 UPDATE까지 보낸 뒤에 경쟁시킨다
                it.flush()
                future = executor.submit(Callable { runCatching(second) })
                val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
                while (longOf("SELECT count(*) FROM pg_locks WHERE NOT granted") == 0L) {
                    check(!future.isDone && System.nanoTime() < deadline) { "잠금 대기가 생기지 않았다" }
                    Thread.sleep(20)
                }
            }
            return future.get(10, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }
}
