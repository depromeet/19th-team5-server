package com.depromeet.core.admin

import org.hamcrest.Matchers.contains
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.patch

/** 설계: docs/design/admin.md 「감사 로그」 (OPS-07, MEM-13). 작업마다 남는 내용은 그 작업의 테스트가 확인한다 */
class AuditLogApiTest : AdminApiTestBase() {
    @Test
    fun `날짜와 운영자와 작업과 대상으로 거르고 최신순으로 준다`() {
        val member = member("회원")
        log("2026-12-01T14:59:59Z", "TICKET_GRANT", member) // 한국 12월 1일
        log("2026-12-01T15:00:00Z", "TICKET_GRANT", member) // 한국 12월 2일
        log("2026-12-02T14:59:59Z", "ROOM_CANCEL", null)
        log("2026-12-02T15:00:00Z", "TICKET_REVOKE", member)

        adminGet("/audit-logs").andExpect { jsonPath("$.items[*].id") { value(contains(4, 3, 2, 1)) } }
        adminGet("/audit-logs?from=2026-12-02&to=2026-12-02").andExpect { jsonPath("$.items[*].id") { value(contains(3, 2)) } }
        adminGet("/audit-logs?action=TICKET_GRANT&memberId=$member").andExpect { jsonPath("$.items[*].id") { value(contains(2, 1)) } }
        adminGet("/audit-logs?adminId=$member").andExpect { jsonPath("$.items.length()") { value(0) } }
    }

    @Test
    fun `대상 회원이 탈퇴하면 사유를 지우고 회원 ID와 탈퇴한 사용자로 준다`() {
        val token = signup("bob@example.com")
        val bob = longOf("SELECT id FROM member WHERE email = 'bob@example.com'")
        log("2026-12-01T00:00:00Z", "TICKET_GRANT", bob)
        log("2026-12-02T00:00:00Z", "TICKET_GRANT", member("다른회원"))

        mockMvc.delete("/api/v1/members/me") { bearer(token) }.andExpect { status { isNoContent() } }

        adminGet("/audit-logs").andExpect {
            jsonPath("$.items[0].reason") { value("사유") }
            jsonPath("$.items[1].reason") { value(nullValue()) }
            jsonPath("$.items[1].member.memberId") { value(bob) }
            jsonPath("$.items[1].member.nickname") { value("탈퇴한 사용자") }
        }
    }

    @Test
    fun `방 등록은 등록한 값을 남긴다`() {
        adminPost(
            "/interview-rooms",
            """{"title":"저녁 방","roomType":"PERSONALITY","startsAt":"2099-12-03T11:00:00Z","intervieweeSeats":2,"interviewerSeats":1}""",
        ).andExpect { status { isCreated() } }

        adminGet("/audit-logs").andExpect {
            jsonPath("$.items[0].action") { value("ROOM_CREATE") }
            jsonPath("$.items[0].room.title") { value("저녁 방") }
            jsonPath("$.items[0].reason") { value(nullValue()) }
            jsonPath("$.items[0].changes[*].field") {
                value(contains("title", "roomType", "scheduleType", "startsAt", "opensAt", "intervieweeSeats", "interviewerSeats"))
            }
            jsonPath("$.items[0].changes[3].after") { value("2099-12-03T11:00:00Z") }
        }
    }

    @Test
    fun `공지는 등록과 바뀐 값이 있는 수정과 삭제를 남긴다`() {
        adminPost("/notices", """{"title":"처음","content":"본문"}""").andExpect { status { isCreated() } }
        val notice = longOf("SELECT id FROM notice")
        change(notice, """{"title":"처음","pinned":false}""")
        change(notice, """{"title":"바뀐 제목","pinned":false}""")
        adminPost("/notices/$notice/delete", """{"reason":"잘못 등록"}""").isNoContent()

        adminGet("/audit-logs").andExpect {
            jsonPath("$.items[*].action") { value(contains("NOTICE_DELETE", "NOTICE_UPDATE", "NOTICE_CREATE")) }
            jsonPath("$.items[*].notice.title") { value(contains("바뀐 제목", "바뀐 제목", "처음")) }
            jsonPath("$.items[0].reason") { value("잘못 등록") }
            jsonPath("$.items[0].changes[*].before") { value(contains("바뀐 제목", "본문")) }
            jsonPath("$.items[1].changes[*].field") { value(contains("title")) }
            jsonPath("$.items[1].changes[0].before") { value("처음") }
            jsonPath("$.items[2].changes[*].field") { value(contains("title", "content", "pinned")) }
        }
    }

    private fun change(
        noticeId: Long,
        body: String,
    ) = mockMvc
        .patch("/api/v1/admin/notices/$noticeId") {
            bearer(admin)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }.andExpect { status { isOk() } }

    private fun log(
        at: String,
        action: String,
        memberId: Long?,
    ) {
        jdbc.update(
            "INSERT INTO audit_log (admin_id, action, member_id, reason, changes, created_at) VALUES (?, ?, ?, '사유', '[]', CAST(? AS TIMESTAMPTZ))",
            adminId,
            action,
            memberId,
            at,
        )
    }
}
