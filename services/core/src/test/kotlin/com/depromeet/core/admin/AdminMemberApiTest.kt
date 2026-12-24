package com.depromeet.core.admin

import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.contains
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 설계: docs/design/admin.md 「회원」 (OPS-01, OPS-03 ~ OPS-05) */
class AdminMemberApiTest : AdminApiTestBase() {
    @Test
    fun `검색은 닉네임이나 이메일의 일부와 지금 상태로 찾고 탈퇴한 회원은 뺀다`() {
        val kim = member("Kim100%")
        val restricted = member("제한", warningCount = 2, restrictedUntil = Instant.now() + Duration.ofDays(1))
        val expired = member("지난제한", warningCount = 2, restrictedUntil = Instant.now() - Duration.ofDays(1))
        val withdrawn = member(null)
        jdbc.update("UPDATE member SET status = 'WITHDRAWN', email = NULL, password_hash = NULL WHERE id = ?", withdrawn)

        // `%`도 글자로 찾는다
        search("""{"query":"kim100%"}""").andExpect { jsonPath("$.items[*].memberId") { value(contains(kim.toInt())) } }
        search("""{"query":"ADMIN@"}""").andExpect {
            jsonPath("$.items[*].memberId") { value(contains(adminId.toInt())) }
            jsonPath("$.items[0].email") { value("admin@example.com") }
            jsonPath("$.items[0].role") { value("ADMIN") }
        }
        search("""{"status":"RESTRICTED"}""").andExpect { jsonPath("$.items[*].memberId") { value(contains(restricted.toInt())) } }
        search("{}").andExpect {
            jsonPath("$.items[*].memberId") {
                value(contains(expired.toInt(), restricted.toInt(), kim.toInt(), adminId.toInt()))
            }
            jsonPath("$.items[0].status") { value("ACTIVE") }
            jsonPath("$.nextPageToken") { value(nullValue()) }
        }
    }

    @Test
    fun `51번째 회원은 다음 쪽에 나오고 깨진 pageToken은 400이다`() {
        // 운영자까지 51명이다
        jdbc.update(
            "INSERT INTO member (email, password_hash, role, status, created_at, updated_at) " +
                "SELECT 'p' || i || '@example.com', '{bcrypt}h', 'MEMBER', 'ACTIVE', now() + interval '1 second', now() " +
                "FROM generate_series(1, 50) i",
        )

        val first = search("{}").andExpect { jsonPath("$.items.length()") { value(50) } }
        search("""{"pageToken":"${nextPageTokenOf(first)}"}""").andExpect {
            jsonPath("$.items[*].memberId") { value(contains(adminId.toInt())) }
            jsonPath("$.nextPageToken") { value(nullValue()) }
        }
        // base64가 아님, 공백으로 나뉘지 않음, 시각이 아님("x 1")
        for (broken in listOf("%", "broken", "eCAx")) search("""{"pageToken":"$broken"}""").isBadRequest()
    }

    @Test
    fun `상세는 경고와 제한과 잔액과 작업 수를 주고 탈퇴한 회원은 404다`() {
        val until = Instant.parse("2099-01-01T00:00:00Z")
        val member = member("회원", warningCount = 2, restrictedUntil = until)
        adjust(member, "GRANT", 1).isNoContent()

        adminGet("/members/$member").andExpect {
            status { isOk() }
            jsonPath("$.memberId") { value(member) }
            jsonPath("$.nickname") { value("회원") }
            jsonPath("$.status") { value("RESTRICTED") }
            jsonPath("$.warningCount") { value(2) }
            jsonPath("$.restrictedUntil") { value(until.toString()) }
            jsonPath("$.ticketBalance") { value(3) }
            jsonPath("$.auditLogCount") { value(1) }
        }
        jdbc.update("UPDATE member SET status = 'WITHDRAWN', email = NULL, password_hash = NULL WHERE id = ?", member)
        adminGet("/members/$member").isNotFound()
        adjust(member, "GRANT", 1).isNotFound()
    }

    @Test
    fun `예약 이력은 면접 시각 최신순이고 다음 쪽으로 이어진다`() {
        val member = member("회원")
        val now = Instant.now()
        val oldest = reserve(room(startsAt = now - Duration.ofDays(60)), member, "INTERVIEWER", "NO_SHOW", droppedOut = true)
        for (i in 1..49L) reserve(room(startsAt = now - Duration.ofDays(i)), member, "INTERVIEWER", "CANCELED", "ROOM_CANCELED")
        reserve(room(startsAt = now + Duration.ofDays(1)), member, "INTERVIEWER")

        val first = adminGet("/members/$member/reservations")
        first.andExpect {
            jsonPath("$.items.length()") { value(50) }
            jsonPath("$.items[0].status") { value("RESERVED") }
            jsonPath("$.items[1].status") { value("CANCELED") }
            jsonPath("$.items[1].cancelReason") { value("ROOM_CANCELED") }
            jsonPath("$.items[0].roomTitle") { value("방") }
        }
        adminGet("/members/$member/reservations?pageToken=${nextPageTokenOf(first)}").andExpect {
            jsonPath("$.items[*].reservationId") { value(contains(oldest.toInt())) }
            jsonPath("$.items[0].status") { value("DROPPED_OUT") }
        }
    }

    @Test
    fun `면접권 내역은 줄마다 그때의 잔액을 주고 다음 쪽에서도 이어진다`() {
        val member = member("회원")
        val room = room()
        reserve(room, member, "INTERVIEWEE")
        jdbc.update(
            "INSERT INTO ticket_transaction (member_id, type, amount, created_at) SELECT ?, 'ADMIN_GRANT', 1, now() FROM generate_series(1, 49)",
            member,
        )

        val first = adminGet("/members/$member/ticket-transactions")
        first.andExpect {
            jsonPath("$.items.length()") { value(50) }
            jsonPath("$.items[0].type") { value("ADMIN_GRANT") }
            jsonPath("$.items[0].balance") { value(50) }
            jsonPath("$.items[0].room") { value(nullValue()) }
            jsonPath("$.items[49].type") { value("RESERVE") }
            jsonPath("$.items[49].amount") { value(-1) }
            jsonPath("$.items[49].balance") { value(1) }
            jsonPath("$.items[49].room.id") { value(room) }
        }
        adminGet("/members/$member/ticket-transactions?pageToken=${nextPageTokenOf(first)}").andExpect {
            jsonPath("$.items[*].type") { value(contains("SIGNUP")) }
            jsonPath("$.items[0].balance") { value(2) }
        }
    }

    @Test
    fun `회수는 잔액까지만 되고 전후 잔액을 남긴다`() {
        val member = member("회원")

        adjust(member, "REVOKE", 3).isConflict()
        adjust(member, "REVOKE", 2).isNoContent()

        assertThat(balanceOf(member)).isZero()
        adminGet("/audit-logs").andExpect {
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].action") { value("TICKET_REVOKE") }
            jsonPath("$.items[0].member.memberId") { value(member) }
            jsonPath("$.items[0].changes[0].field") { value("ticketBalance") }
            jsonPath("$.items[0].changes[0].before") { value(2) }
            jsonPath("$.items[0].changes[0].after") { value(0) }
        }
    }

    @Test
    fun `한 번에 11장은 지급할 수 없다`() {
        adjust(member("회원"), "GRANT", 11).isBadRequest()
    }

    @Test
    fun `같은 requestId는 내용이 같으면 한 번만 반영하고 다르면 409다`() {
        val member = member("회원")
        val requestId = UUID.randomUUID()

        repeat(2) { adjust(member, "GRANT", 1, requestId).isNoContent() }
        adjust(member, "GRANT", 2, requestId).isConflict()
        cancelWarning(member, requestId).isConflict()
        // 다른 회원이면 회원 행 잠금으로 막지 못하지만 저장된 로그가 보인다
        adjust(member("다른회원"), "GRANT", 1, requestId).isConflict()

        assertThat(balanceOf(member)).isEqualTo(3)
        assertThat(auditCount()).isOne()
    }

    @Test
    fun `경고를 취소해 1회가 되면 이용 제한이 풀리고 0회면 409다`() {
        val member = member("회원", warningCount = 2, restrictedUntil = Instant.now() + Duration.ofDays(3))
        val requestId = UUID.randomUUID()

        repeat(2) { cancelWarning(member, requestId).isNoContent() }
        adminGet("/members/$member").andExpect {
            jsonPath("$.warningCount") { value(1) }
            jsonPath("$.status") { value("ACTIVE") }
        }
        cancelWarning(member).isNoContent()
        cancelWarning(member).isConflict()
        // 제한이 끝나 0회로 초기화된 회원
        cancelWarning(member("지난제한", warningCount = 2, restrictedUntil = Instant.now() - Duration.ofDays(1))).isConflict()
    }

    @Test
    fun `제한 중에 쌓인 3회째 경고를 취소하면 제한은 그대로다`() {
        val until = Instant.parse("2099-01-01T00:00:00Z")
        val member = member("회원", warningCount = 3, restrictedUntil = until)

        cancelWarning(member).isNoContent()

        adminGet("/members/$member").andExpect {
            jsonPath("$.warningCount") { value(2) }
            jsonPath("$.restrictedUntil") { value(until.toString()) }
        }
        adminGet("/audit-logs").andExpect { jsonPath("$.items[0].changes[*].field") { value(contains("warningCount")) } }
    }

    @Test
    fun `이용 제한을 해제하면 경고도 0회가 되고 제한 중이 아니면 409다`() {
        val member = member("회원", warningCount = 2, restrictedUntil = Instant.now() + Duration.ofDays(3))

        adminPost("/members/$member/lift-restriction", REASON).isNoContent()
        adminPost("/members/$member/lift-restriction", REASON).isConflict()

        adminGet("/members/$member").andExpect {
            jsonPath("$.warningCount") { value(0) }
            jsonPath("$.restrictedUntil") { value(nullValue()) }
        }
        adminGet("/audit-logs").andExpect { jsonPath("$.items[0].action") { value("RESTRICTION_LIFT") } }
    }

    private fun search(body: String) = adminPost("/members/search", body)

    private fun adjust(
        memberId: Long,
        type: String,
        count: Int,
        requestId: UUID = UUID.randomUUID(),
    ) = adminPost("/members/$memberId/adjust-tickets", """{"requestId":"$requestId","type":"$type","count":$count,"reason":"문의 보상"}""")

    private fun cancelWarning(
        memberId: Long,
        requestId: UUID = UUID.randomUUID(),
    ) = adminPost("/members/$memberId/cancel-warning", """{"requestId":"$requestId","reason":"문의 보상"}""")

    private companion object {
        const val REASON = """{"reason":"오판"}"""
    }
}
