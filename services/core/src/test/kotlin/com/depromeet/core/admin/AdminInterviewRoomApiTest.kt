package com.depromeet.core.admin

import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.contains
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.delete
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 설계: docs/design/admin.md 「면접방」 (OPS-01, OPS-02) */
class AdminInterviewRoomApiTest : AdminApiTestBase() {
    @Test
    fun `목록은 그날의 공개 전 방과 취소된 방도 시각 순으로 주고 상태로 거른다`() {
        val canceled = room(startsAt = at(10), cancelReason = "UNDERSTAFFED")
        reserve(canceled, member("면접자"), "INTERVIEWEE", "CANCELED", "ROOM_CANCELED")
        reserve(canceled, member("본인취소"), "INTERVIEWEE", "CANCELED", "MEMBER")
        val notOpened = room(startsAt = at(9), opensAt = at(8))
        room(startsAt = at(9) + Duration.ofDays(1))

        adminGet("/interview-rooms?date=$DAY").andExpect {
            status { isOk() }
            jsonPath("$.items[*].id") { value(contains(notOpened.toInt(), canceled.toInt())) }
            jsonPath("$.items[0].status") { value("OPEN") }
            jsonPath("$.items[0].seats.INTERVIEWEE.reserved") { value(0) }
            jsonPath("$.items[0].compensationStatus") { value("NOT_ELIGIBLE") }
            jsonPath("$.items[1].cancelReason") { value("UNDERSTAFFED") }
            jsonPath("$.items[1].seats.INTERVIEWEE.total") { value(2) }
            jsonPath("$.items[1].seats.INTERVIEWEE.reserved") { value(1) }
        }
        adminGet("/interview-rooms?date=$DAY&status=CANCELED").andExpect {
            jsonPath("$.items[*].id") { value(contains(canceled.toInt())) }
        }
    }

    @Test
    fun `일찍 끝난 방은 실제 종료 시각부터 FINISHED다`() {
        val room = room(startsAt = Instant.now() - Duration.ofMinutes(30))
        jdbc.update("UPDATE interview_room SET finished_at = now() - interval '1 minute' WHERE id = ?", room)

        adminGet("/interview-rooms/$room").andExpect { jsonPath("$.status") { value("FINISHED") } }
    }

    @Test
    fun `상세는 참가자를 예약마다 주고 중도 이탈과 평가표 제출 수를 구분한다`() {
        val room = room(startsAt = Instant.now() - Duration.ofHours(1))
        val interviewer = reserve(room, member("면접관"), "INTERVIEWER", "ATTENDED")
        val interviewee = reserve(room, member("면접자"), "INTERVIEWEE", "ATTENDED")
        reserve(room, member("이탈"), "INTERVIEWEE", "NO_SHOW", droppedOut = true)
        reserve(room, member("노쇼면접관"), "INTERVIEWER", "NO_SHOW")
        reserve(room, member("본인취소"), "INTERVIEWEE", "CANCELED", "MEMBER")
        val withdrawn = member(null)
        reserve(room, withdrawn, "INTERVIEWEE", "NO_SHOW")
        jdbc.update("UPDATE member SET status = 'WITHDRAWN', email = NULL, password_hash = NULL WHERE id = ?", withdrawn)
        jdbc.update(
            "INSERT INTO evaluation (interviewer_reservation_id, interviewee_reservation_id, created_at) VALUES (?, ?, now())",
            interviewer,
            interviewee,
        )

        adminGet("/interview-rooms/$room").andExpect {
            status { isOk() }
            jsonPath("$.id") { value(room) }
            jsonPath("$.noShowCount") { value(1) }
            jsonPath("$.compensation") { value(nullValue()) }
            jsonPath("$.participants[*].member.nickname") { value(contains("면접관", "면접자", "이탈", "노쇼면접관", "본인취소")) }
            jsonPath("$.participants[*].status") { value(contains("ATTENDED", "ATTENDED", "DROPPED_OUT", "NO_SHOW", "CANCELED")) }
            jsonPath("$.participants[0].evaluation.submitted") { value(1) }
            jsonPath("$.participants[0].evaluation.total") { value(1) }
            jsonPath("$.participants[3].evaluation") { value(nullValue()) }
            jsonPath("$.participants[4].cancelReason") { value("MEMBER") }
        }
        adminGet("/interview-rooms/99999").isNotFound()
    }

    @Test
    fun `취소하면 사유를 감사 로그에 남기고 사유가 비면 400이다`() {
        val room = room()

        adminPost("/interview-rooms/$room/cancel", """{"reason":"  "}""").isBadRequest()
        assertThat(auditCount()).isZero()
        adminPost("/interview-rooms/$room/cancel", """{"reason":"서버 점검"}""").isNoContent()

        adminGet("/interview-rooms/$room").andExpect { jsonPath("$.cancelReason") { value("OPERATOR") } }
        adminGet("/audit-logs").andExpect {
            jsonPath("$.items[0].action") { value("ROOM_CANCEL") }
            jsonPath("$.items[0].admin.nickname") { value("운영") }
            jsonPath("$.items[0].room.id") { value(room) }
            jsonPath("$.items[0].reason") { value("서버 점검") }
            jsonPath("$.items[0].changes[0].before") { value("OPEN") }
            jsonPath("$.items[0].changes[0].after") { value("CANCELED") }
        }
    }

    @Test
    fun `전원 노쇼인 방은 한 번만 보상하고 면접자는 면접권을 전원은 경고 취소를 받는다`() {
        val room = room(startsAt = Instant.now() - Duration.ofHours(1), cancelReason = "UNDERSTAFFED")
        val restrictedUntil = Instant.now() + Duration.ofDays(6)
        val interviewee = member("면접자", warningCount = 2, restrictedUntil = restrictedUntil)
        val interviewer = member("면접관")
        val canceled = member("본인취소", warningCount = 1)
        reserve(room, interviewee, "INTERVIEWEE", "NO_SHOW")
        reserve(room, interviewer, "INTERVIEWER", "NO_SHOW")
        reserve(room, canceled, "INTERVIEWEE", "CANCELED", "MEMBER")
        adminGet("/interview-rooms/$room").andExpect { jsonPath("$.compensationStatus") { value("AVAILABLE") } }

        adminPost("/interview-rooms/$room/compensate", REASON).isNoContent()
        adminPost("/interview-rooms/$room/compensate", REASON).isConflict()

        assertThat(balanceOf(interviewee)).isEqualTo(2)
        assertThat(balanceOf(interviewer)).isEqualTo(2)
        assertThat(warningCountOf(interviewee)).isEqualTo(1)
        assertThat(warningCountOf(interviewer)).isZero()
        assertThat(warningCountOf(canceled)).isEqualTo(1)
        // 참가자마다 한 건. 바뀐 값이 없는 면접관도 남긴다
        assertThat(auditCount()).isEqualTo(2)
        adminGet("/audit-logs?memberId=$interviewer").andExpect { jsonPath("$.items[0].changes.length()") { value(0) } }
        adminGet("/audit-logs?memberId=$interviewee").andExpect {
            jsonPath("$.items[0].changes[*].field") { value(contains("warningCount", "restrictedUntil", "ticketBalance")) }
        }
        adminGet("/interview-rooms/$room").andExpect {
            jsonPath("$.compensationStatus") { value("COMPENSATED") }
            jsonPath("$.compensation.at") { exists() }
            jsonPath("$.compensation.admin.nickname") { value("운영") }
        }
    }

    @Test
    fun `중도 이탈이 있거나 남은 참가자가 없는 방은 보상할 수 없다`() {
        val droppedOut = room(startsAt = Instant.now() - Duration.ofHours(1))
        reserve(droppedOut, member("이탈"), "INTERVIEWEE", "NO_SHOW", droppedOut = true)
        val empty = room(startsAt = Instant.now() - Duration.ofHours(1))

        adminPost("/interview-rooms/$droppedOut/compensate", REASON).isConflict()
        adminPost("/interview-rooms/$empty/compensate", REASON).isConflict()
        adminPost("/interview-rooms/99999/compensate", REASON).isNotFound()
        assertThat(auditCount()).isZero()
    }

    @Test
    fun `운영자가 아니면 403이고 탈퇴한 운영자의 토큰은 401이다`() {
        adminGet("/interview-rooms", token = signup("user@example.com")).andExpect { status { isForbidden() } }

        mockMvc.delete("/api/v1/members/me") { bearer(admin) }.andExpect { status { isNoContent() } }
        adminGet("/interview-rooms").andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value("INVALID_TOKEN") }
        }
    }

    private companion object {
        const val REASON = """{"reason":"음성 서버 장애"}"""
        val DAY: LocalDate = LocalDate.now(ZoneId.of("Asia/Seoul")).plusDays(3)

        /** [DAY]의 한국 시각 [hour]시 */
        fun at(hour: Int): Instant = DAY.atTime(hour, 0).atZone(ZoneId.of("Asia/Seoul")).toInstant()
    }
}
