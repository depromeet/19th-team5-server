package com.depromeet.core.admin

import com.depromeet.core.interview.service.InterviewLookup
import com.depromeet.core.interview.service.InterviewQueryService
import com.depromeet.core.notification.service.NotificationScheduleService
import com.depromeet.core.reservation.repository.InterviewerLikeRepository
import com.depromeet.core.reservation.service.InterviewLifecycleService
import com.depromeet.core.reservation.service.LifecycleResult
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.contains
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.time.Duration
import java.time.Instant

/** 시연용 자유방 (RSV-12). 설계: docs/design/reservation.md 「시연용 자유방」 */
class OnDemandRoomApiTest : AdminApiTestBase() {
    @Autowired lateinit var queryService: InterviewQueryService

    @Autowired lateinit var lifecycleService: InterviewLifecycleService

    @Autowired lateinit var notificationScheduleService: NotificationScheduleService

    @Autowired lateinit var likeRepository: InterviewerLikeRepository

    @Test
    fun `만들고 예약하고 시작해 평가와 결과까지 진행하고 면접권과 집계에는 남기지 않는다`() {
        val interviewee = participant("a@example.com", "면접자")
        val interviewer = participant("b@example.com", "면접관")
        val absent = participant("c@example.com", "불참자")
        val regular = room(startsAt = Instant.now() + Duration.ofMinutes(1))
        val room = createOnDemand()

        // 오늘 목록의 맨 앞에 시각 없이 나온다. 다른 날짜에는 나오지 않는다
        memberGet("/interview-rooms?role=INTERVIEWEE", interviewee).andExpect {
            jsonPath("$.items[0].id") { value(room) }
            jsonPath("$.items[0].scheduleType") { value("ON_DEMAND") }
            jsonPath("$.items[0].status") { value("OPEN") }
            jsonPath("$.items[0].startsAt") { value(nullValue()) }
            jsonPath("$.items[0].endsAt") { value(nullValue()) }
        }
        memberGet("/interview-rooms?role=INTERVIEWEE&date=2030-01-01", interviewee).andExpect { jsonPath("$.items.length()") { value(0) } }

        // 서류가 없어도 예약한다
        val intervieweeReservation = reserveByApi(room, interviewee, "INTERVIEWEE")
        val interviewerReservation = reserveByApi(room, interviewer, "INTERVIEWER")
        reserveByApi(room, absent, "INTERVIEWER")
        memberGet("/reservations/$interviewerReservation", interviewer).andExpect {
            jsonPath("$.room.startsAt") { value(nullValue()) }
            jsonPath("$.cancelableUntil") { value(nullValue()) }
            jsonPath("$.ticketReward") { value(0) }
        }

        // 시작하기 전에도 서류와 평가 현황을 보고 질문을 쓴다
        memberGet("/interview-rooms/$room/interviewees", interviewer).andExpect { status { isOk() } }
        memberGet("/interview-rooms/$room/evaluations", interviewer).andExpect { jsonPath("$.deadline") { value(nullValue()) } }
        saveQuestion(room, intervieweeReservation, interviewer).andExpect { status { isOk() } }
        evaluate(room, intervieweeReservation, interviewer).isConflict("EVALUATION_CLOSED")
        assertThat(infoOf(room).startsAt).isNull()
        for (member in listOf("a", "b")) {
            assertThat(lifecycleService.recordAttendance(room, memberIdOf(member), Instant.now())).isEqualTo(LifecycleResult.OK)
        }

        adminPost("/interview-rooms/$room/start", "").isNoContent()

        assertThat(infoOf(room).startsAt).isNotNull()
        saveQuestion(room, intervieweeReservation, interviewer).isConflict("QUESTION_CLOSED")
        memberGet("/interview-rooms/$room", interviewee).andExpect {
            jsonPath("$.status") { value("IN_PROGRESS") }
            jsonPath("$.endsAt") { exists() }
        }

        assertThat(lifecycleService.finish(room, Instant.now())).isEqualTo(LifecycleResult.OK)

        assertThat(statusOf(room, "c")).isEqualTo("NO_SHOW")
        assertThat(warningCountOf(memberIdOf("c"))).isZero()
        // 불참한 면접관을 기다리지 않고 결과가 열린다. 면접권 보상은 없다
        evaluate(room, intervieweeReservation, interviewer).andExpect {
            status { isCreated() }
            jsonPath("$.ticketGranted") { value(0) }
        }
        memberGet("/reservations/$intervieweeReservation/result", interviewee).andExpect {
            status { isOk() }
            jsonPath("$.room.scheduleType") { value("ON_DEMAND") }
            jsonPath("$.room.startsAt") { value(nullValue()) }
            jsonPath("$.room.startedAt") { exists() }
            jsonPath("$.interviewers.length()") { value(1) }
        }
        mockMvc
            .put("/api/v1/reservations/$intervieweeReservation/likes/$interviewerReservation") { bearer(interviewee) }
            .isNoContent()
        assertThat(notificationScheduleService.createResults()).isEqualTo(1)
        memberGet("/notifications", interviewee).andExpect {
            jsonPath("$.items[0].type") { value("RESULT_ARRIVED") }
            jsonPath("$.items[0].scheduleType") { value("ON_DEMAND") }
        }

        memberGet("/members/me/interview-records", interviewee).andExpect {
            jsonPath("$.items[0].startedAt") { exists() }
            jsonPath("$.items[0].resultOpen") { value(true) }
        }
        memberGet("/members/me/questions", interviewer).andExpect {
            jsonPath("$.groups[0].roomId") { value(room) }
            jsonPath("$.groups[0].scheduleType") { value("ON_DEMAND") }
        }
        // 끝난 지 50분이 지나도 참여 횟수에 들어가지 않는다
        jdbc.update(
            "UPDATE interview_room SET opens_at = opens_at - interval '2 hours', started_at = started_at - interval '1 hour' WHERE id = ?",
            room,
        )
        memberGet("/members/me", interviewee).andExpect {
            jsonPath("$.intervieweeCount") { value(0) }
            jsonPath("$.topKeywords.length()") { value(0) }
            jsonPath("$.ticketBalance") { value(2) }
        }
        assertThat(likeRepository.countReceived(memberIdOf("b"))).isZero()
        assertThat(balanceOf(memberIdOf("b"))).isEqualTo(2)
        memberGet("/interview-rooms?role=INTERVIEWEE", interviewee).andExpect {
            jsonPath("$.items[*].id") { value(contains(regular.toInt())) }
        }

        adminGet("/audit-logs").andExpect {
            jsonPath("$.items[*].action") { value(contains("ROOM_START", "ROOM_CREATE")) }
            jsonPath("$.items[0].room.startsAt") { value(nullValue()) }
            jsonPath("$.items[0].reason") { value(nullValue()) }
        }
    }

    @Test
    fun `자유방에 시각을 보내거나 정규방에 시각이 없으면 400이다`() {
        adminPost("/interview-rooms", createBody("""  "scheduleType":"ON_DEMAND","startsAt":"2030-01-01T00:00:00Z",""")).isBadRequest()
        adminPost("/interview-rooms", createBody("")).isBadRequest()
    }

    @Test
    fun `정규방, 한쪽 역할이 없는 방, 시작한 방, 취소된 방은 시작할 수 없다`() {
        adminPost("/interview-rooms/${room()}/start", "").isConflict()
        adminPost("/interview-rooms/99999/start", "").isNotFound()
        val room = createOnDemand()
        reserve(room, member("면접자"), "INTERVIEWEE", cancelReason = null)
        adminPost("/interview-rooms/$room/start", "").isConflict()

        reserve(room, member("면접관"), "INTERVIEWER")
        adminPost("/interview-rooms/$room/start", "").isNoContent()
        adminPost("/interview-rooms/$room/start", "").isConflict()
        adminPost("/interview-rooms/$room/cancel", REASON).isConflict("RESERVATION_LOCKED")

        val canceled = createOnDemand()
        adminPost("/interview-rooms/$canceled/cancel", REASON).isNoContent()
        adminPost("/interview-rooms/$canceled/start", "").isConflict()
    }

    @Test
    fun `끝나지 않은 자유방은 하나만 예약하고 정규방 예약과는 서로 막지 않는다`() {
        val token = participant("a@example.com", "면접자")
        val memberId = memberIdOf("a")
        reserve(room(startsAt = Instant.now() + Duration.ofMinutes(10)), memberId, "INTERVIEWER")
        val first = createOnDemand()
        val second = createOnDemand()
        reserveByApi(first, token, "INTERVIEWER")

        requestReservation(first, token, "INTERVIEWEE").isConflict("ALREADY_RESERVED")
        requestReservation(second, token, "INTERVIEWEE").isConflict("ALREADY_RESERVED")

        val opened = room(startsAt = Instant.now() + Duration.ofHours(5))
        requestReservation(opened, token, "INTERVIEWER").andExpect { status { isCreated() } }
        // 예정 종료 시각이 지나면 끝난 방이다
        jdbc.update(
            "UPDATE interview_room SET opens_at = now() - interval '1 hour', started_at = now() - interval '30 minutes' WHERE id = ?",
            first,
        )
        requestReservation(first, token, "INTERVIEWER").isConflict("RESERVATION_LOCKED")
        reserveByApi(second, token, "INTERVIEWEE")
    }

    @Test
    fun `출석한 뒤에도 시작 전까지 본인이 취소하고 면접권은 늘지 않는다`() {
        val token = participant("a@example.com", "면접자")
        val room = createOnDemand()
        val reservation = reserveByApi(room, token, "INTERVIEWEE")
        lifecycleService.recordAttendance(room, memberIdOf("a"), Instant.now())

        cancelReservation(reservation, token).isNoContent()
        assertThat(statusOf(room, "a")).isEqualTo("CANCELED")
        assertThat(balanceOf(memberIdOf("a"))).isEqualTo(2)

        val again = reserveByApi(room, token, "INTERVIEWEE")
        reserve(room, member("면접관"), "INTERVIEWER")
        adminPost("/interview-rooms/$room/start", "").isNoContent()
        cancelReservation(again, token).isConflict("RESERVATION_LOCKED")
    }

    @Test
    fun `운영자가 취소하면 출석한 예약도 취소하고 환불을 알리지 않는다`() {
        val token = participant("a@example.com", "면접자")
        val room = createOnDemand()
        reserveByApi(room, token, "INTERVIEWEE")
        lifecycleService.recordAttendance(room, memberIdOf("a"), Instant.now())

        adminPost("/interview-rooms/$room/cancel", REASON).isNoContent()

        assertThat(statusOf(room, "a")).isEqualTo("CANCELED")
        assertThat(balanceOf(memberIdOf("a"))).isEqualTo(2)
        assertThat(queryService.find(room)).isEqualTo(InterviewLookup.Closed)
        memberGet("/notifications", token).andExpect {
            jsonPath("$.items[0].type") { value("ROOM_CANCELED") }
            jsonPath("$.items[0].ticketRefunded") { value(nullValue()) }
        }
    }

    @Test
    fun `종료 보고가 없는 방은 시작 31분 뒤 경고 없이 노쇼로 확정하고 보상 대상이 아니다`() {
        val room = createOnDemand()
        val absent = member("면접자")
        reserve(room, absent, "INTERVIEWEE")
        reserve(room, member("면접관"), "INTERVIEWER")
        startedAgo(room, minutes = 30)
        assertThat(lifecycleService.closeDueRooms()).isZero()
        assertThat(lifecycleService.recordAttendance(room, absent, Instant.now())).isEqualTo(LifecycleResult.CLOSED)

        startedAgo(room, minutes = 31)
        assertThat(lifecycleService.closeDueRooms()).isEqualTo(1)
        assertThat(lifecycleService.closeDueRooms()).isZero()

        assertThat(longOf("SELECT count(*) FROM reservation WHERE room_id = ? AND status = 'NO_SHOW'", room)).isEqualTo(2)
        assertThat(warningCountOf(absent)).isZero()
        // 늦게 온 종료 보고는 다시 확정하지 않는다
        assertThat(lifecycleService.finish(room, Instant.now())).isEqualTo(LifecycleResult.OK)
        adminGet("/interview-rooms/$room").andExpect {
            jsonPath("$.noShowCount") { value(2) }
            jsonPath("$.compensationStatus") { value("NOT_ELIGIBLE") }
        }
        adminPost("/interview-rooms/$room/compensate", REASON).isConflict()
    }

    @Test
    fun `어제 만든 자유방은 끝나기 전까지 운영자의 오늘 목록에도 나오고 예약 이력에도 나온다`() {
        val room = createOnDemand()
        val memberId = member("면접자")
        reserve(room, memberId, "INTERVIEWEE")
        jdbc.update("UPDATE interview_room SET opens_at = opens_at - interval '1 day' WHERE id = ?", room)

        adminGet("/interview-rooms").andExpect {
            jsonPath("$.items[*].id") { value(contains(room.toInt())) }
            jsonPath("$.items[0].scheduleType") { value("ON_DEMAND") }
        }
        adminGet("/members/$memberId/reservations").andExpect {
            jsonPath("$.items[0].roomId") { value(room) }
            jsonPath("$.items[0].startsAt") { value(nullValue()) }
        }

        jdbc.update("UPDATE interview_room SET started_at = opens_at WHERE id = ?", room)
        adminGet("/interview-rooms").andExpect { jsonPath("$.items.length()") { value(0) } }
    }

    private fun createOnDemand(): Long {
        val body =
            adminPost("/interview-rooms", createBody(""" "scheduleType":"ON_DEMAND","""))
                .andExpect { status { isCreated() } }
                .andReturn()
                .response.contentAsString
        return Regex("\"id\":(\\d+)").find(body)!!.groupValues[1].toLong()
    }

    private fun createBody(schedule: String) =
        """{$schedule"title":"시연","roomType":"PERSONALITY","intervieweeSeats":2,"interviewerSeats":2}"""

    private fun participant(
        email: String,
        nickname: String,
    ): String {
        val token = signup(email)
        jdbc.update("UPDATE member SET nickname = ?, avatar_id = 1 WHERE email = ?", nickname, email)
        return token
    }

    private fun memberIdOf(name: String): Long = longOf("SELECT id FROM member WHERE email = ?", "$name@example.com")

    private fun memberGet(
        path: String,
        token: String,
    ): ResultActionsDsl = mockMvc.get("/api/v1$path") { bearer(token) }

    private fun requestReservation(
        roomId: Long,
        token: String,
        role: String,
    ): ResultActionsDsl =
        mockMvc.post("/api/v1/reservations") {
            bearer(token)
            contentType = MediaType.APPLICATION_JSON
            content = """{"roomId":$roomId,"role":"$role"}"""
        }

    private fun reserveByApi(
        roomId: Long,
        token: String,
        role: String,
    ): Long {
        val body =
            requestReservation(roomId, token, role)
                .andExpect { status { isCreated() } }
                .andReturn()
                .response.contentAsString
        return Regex("\"id\":(\\d+)").find(body)!!.groupValues[1].toLong()
    }

    private fun cancelReservation(
        reservationId: Long,
        token: String,
    ): ResultActionsDsl = mockMvc.delete("/api/v1/reservations/$reservationId") { bearer(token) }

    private fun saveQuestion(
        roomId: Long,
        intervieweeId: Long,
        token: String,
    ): ResultActionsDsl =
        mockMvc.put("/api/v1/interview-rooms/$roomId/interviewees/$intervieweeId/questions") {
            bearer(token)
            contentType = MediaType.APPLICATION_JSON
            content = """{"items":[{"question":"질문","intent":"의도"}]}"""
        }

    private fun evaluate(
        roomId: Long,
        intervieweeId: Long,
        token: String,
    ): ResultActionsDsl =
        mockMvc.post("/api/v1/interview-rooms/$roomId/evaluations") {
            bearer(token)
            contentType = MediaType.APPLICATION_JSON
            content = """{"intervieweeId":$intervieweeId,"goodKeywords":["SPECIFIC_EXAMPLE"],"improvementKeywords":["NONE"]}"""
        }

    private fun infoOf(roomId: Long) = (queryService.find(roomId) as InterviewLookup.Found).info

    private fun statusOf(
        roomId: Long,
        name: String,
    ): String =
        jdbc.queryForObject(
            "SELECT status FROM reservation WHERE room_id = ? AND member_id = ? ORDER BY id DESC LIMIT 1",
            String::class.java,
            roomId,
            memberIdOf(name),
        )!!

    private fun startedAgo(
        roomId: Long,
        minutes: Int,
    ) = jdbc.update(
        "UPDATE interview_room SET opens_at = now() - interval '1 hour', started_at = now() - make_interval(mins => ?) WHERE id = ?",
        minutes,
        roomId,
    )

    private companion object {
        const val REASON = """{"reason":"시연 취소"}"""
    }
}
