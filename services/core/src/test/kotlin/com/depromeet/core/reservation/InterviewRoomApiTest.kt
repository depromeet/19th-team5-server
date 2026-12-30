package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.loginBody
import com.depromeet.core.reservation.domain.InterviewRoomPolicy
import com.depromeet.core.signupBody
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockHttpServletRequestDsl
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

/**
 * 설계: docs/design/reservation.md 「테스트 · API」.
 * 시각은 지금 기준 상대값이다. 한국 날짜 경계는 30일 뒤 날짜로 본다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class InterviewRoomApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private lateinit var member: String
    private lateinit var admin: String

    @BeforeEach
    fun setUp() {
        jdbc.execute("TRUNCATE reservation, interview_room, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
        member = signup("user@example.com")
        signup("admin@example.com")
        jdbc.update("UPDATE member SET role = 'ADMIN' WHERE email = 'admin@example.com'")
        admin = login("admin@example.com") // 역할은 토큰에 들어 있어서 바꾼 뒤 다시 로그인한다
    }

    // 인증

    @Test
    fun `토큰 없이 부르면 4개 API 모두 401`() {
        listOf(
            mockMvc.get(ROOMS) { param("role", "INTERVIEWEE") },
            mockMvc.get("$ROOMS/1"),
            mockMvc.post(ADMIN_ROOMS) { json(body()) },
            mockMvc.delete("$ADMIN_ROOMS/1"),
        ).forEach { it.andExpect { status { isUnauthorized() } } }
    }

    @Test
    fun `MEMBER 토큰은 운영자 API가 403 FORBIDDEN`() {
        listOf(
            mockMvc.post(ADMIN_ROOMS) {
                bearer(member)
                json(body())
            },
            mockMvc.delete("$ADMIN_ROOMS/1") { bearer(member) },
        ).forEach {
            it.andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value("FORBIDDEN") }
            }
        }
        assertThat(roomCount()).isZero()
    }

    @Test
    fun `탈퇴한 회원의 토큰은 목록과 상세가 401 INVALID_TOKEN`() {
        val id = createId(body(opensAt = past()))
        mockMvc.delete("/api/v1/members/me") { bearer(member) }.andExpect { status { isNoContent() } }

        listOf(list(member, "INTERVIEWEE"), detail(member, id)).forEach {
            it.andExpect {
                status { isUnauthorized() }
                jsonPath("$.code") { value("INVALID_TOKEN") }
            }
        }
    }

    @Test
    fun `온보딩 전 회원과 운영자도 방을 볼 수 있다`() {
        val id = createId(body(opensAt = past()))

        // member는 가입만 했고 온보딩 전이다
        list(member, "INTERVIEWEE", dateOf(daysLater(3))).andExpect { status { isOk() } }
        detail(member, id).andExpect { status { isOk() } }
        list(admin, "INTERVIEWER", dateOf(daysLater(3))).andExpect { status { isOk() } }
        detail(admin, id).andExpect { status { isOk() } }
    }

    // 등록

    @Test
    fun `등록하면 201과 상세 모양의 응답을 주고 Location 헤더는 없다`() {
        val startsAt = daysLater(3)
        post(admin, body(startsAt = startsAt, title = "인성면접 A룸", interviewee = 2, interviewer = 1)).andExpect {
            status { isCreated() }
            header { doesNotExist(HttpHeaders.LOCATION) }
            jsonPath("$.id") { isNumber() }
            jsonPath("$.title") { value("인성면접 A룸") }
            jsonPath("$.roomType") { value("PERSONALITY") }
            jsonPath("$.startsAt") { value(startsAt.toString()) }
            jsonPath("$.endsAt") { value(startsAt.plus(Duration.ofMinutes(50)).toString()) }
            jsonPath("$.status") { value("OPEN") }
            jsonPath("$.seats.INTERVIEWEE.total") { value(2) }
            jsonPath("$.seats.INTERVIEWEE.remaining") { value(2) }
            jsonPath("$.seats.INTERVIEWER.total") { value(1) }
            jsonPath("$.seats.INTERVIEWER.remaining") { value(1) }
            jsonPath("$.myReservationId") { value(null) }
        }
        assertThat(roomCount()).isOne()
    }

    @Test
    fun `opensAt를 안 보내면 시작 날 한국 시각 0시로 저장한다`() {
        val startsAt = kst(dateOf(daysLater(10)), 20, 0)
        post(admin, body(startsAt = startsAt)).andExpect { status { isCreated() } }

        val opensAt = jdbc.queryForObject("SELECT opens_at FROM interview_room", java.sql.Timestamp::class.java)!!.toInstant()
        assertThat(opensAt).isEqualTo(kst(dateOf(startsAt), 0, 0))
    }

    @Test
    fun `이른 아침 슬롯도 같은 날 0시에 공개한다`() {
        val day = dateOf(daysLater(10))
        post(admin, body(startsAt = kst(day, 9, 0))).andExpect { status { isCreated() } }

        val opensAt = jdbc.queryForObject("SELECT opens_at FROM interview_room", java.sql.Timestamp::class.java)!!.toInstant()
        assertThat(opensAt).isEqualTo(kst(day, 0, 0))
    }

    @Test
    fun `보낸 opensAt은 그대로 저장한다 - 지난 시각이면 바로 보인다`() {
        val opensAt = past()
        val id = createId(body(opensAt = opensAt))

        assertThat(jdbc.queryForObject("SELECT opens_at FROM interview_room", java.sql.Timestamp::class.java)!!.toInstant().toEpochMilli())
            .isEqualTo(opensAt.toEpochMilli())
        detail(member, id).andExpect { status { isOk() } }
    }

    @ParameterizedTest
    @MethodSource("invalidBodies")
    fun `규칙에 맞지 않는 등록은 400 INVALID_REQUEST이고 저장하지 않는다`(body: String) {
        post(admin, body).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        assertThat(roomCount()).isZero()
    }

    @Test
    fun `제목은 보이는 글자로 30글자까지 된다`() {
        post(admin, body(title = "가".repeat(30))).andExpect { status { isCreated() } }
        post(admin, body(title = "가".repeat(31))).andExpect { status { isBadRequest() } }
        post(admin, body(title = "👨‍👩‍👧".repeat(30))).andExpect { status { isCreated() } }
    }

    // 목록

    @Test
    fun `한국 날짜 경계로 날짜별 목록이 나뉜다`() {
        val day = dateOf(daysLater(30))
        val start = createId(body(startsAt = kst(day, 9, 0), opensAt = past()))
        val end = createId(body(startsAt = kst(day, 21, 0), opensAt = past()))
        val next = createId(body(startsAt = kst(day.plusDays(1), 9, 0), opensAt = past()))
        val previous = createId(body(startsAt = kst(day.minusDays(1), 21, 0), opensAt = past()))

        assertThat(listIds(day)).containsExactly(start, end)
        assertThat(listIds(day.plusDays(1))).containsExactly(next)
        assertThat(listIds(day.minusDays(1))).containsExactly(previous)
    }

    @Test
    fun `시작 시각 순이고 같으면 id 순이다`() {
        val day = dateOf(daysLater(30))
        val late = createId(body(startsAt = kst(day, 21, 0), opensAt = past()))
        val earlyA = createId(body(startsAt = kst(day, 10, 0), opensAt = past()))
        val earlyB = createId(body(startsAt = kst(day, 10, 0), opensAt = past()))

        assertThat(listIds(day)).containsExactly(earlyA, earlyB, late)
    }

    @Test
    fun `공개 전과 취소된 방은 목록에 안 나오고 정원이 찬 방은 나온다`() {
        val day = dateOf(daysLater(30))
        val visible = createId(body(startsAt = kst(day, 10, 0), opensAt = past()))
        createId(body(startsAt = kst(day, 11, 0), opensAt = Instant.now().plus(Duration.ofDays(1)))) // 공개 전
        val canceled = createId(body(startsAt = kst(day, 14, 0), opensAt = past()))
        cancel(canceled, admin).andExpect { status { isNoContent() } }
        val full = createId(body(startsAt = kst(day, 15, 0), opensAt = past(), interviewee = 1))
        reserve(full, "INTERVIEWEE")

        // 만석 방도 두 역할 모두에게 나온다 (RSV-06). 남은 자리는 응답의 remaining 으로 본다
        assertThat(listIds(day, "INTERVIEWEE")).containsExactly(visible, full)
        assertThat(listIds(day, "INTERVIEWER")).containsExactly(visible, full)
    }

    @Test
    fun `시작 1시간 전이 지난 방도 목록에 나오고 상세는 LOCKED로 200이다`() {
        val id = insertRoomStartingIn(Duration.ofMinutes(50))

        assertThat(listIds(dateOf(Instant.now().plus(Duration.ofMinutes(50))))).contains(id)
        detail(member, id).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("LOCKED") }
        }
    }

    @Test
    fun `날짜를 안 보내면 오늘 한국 날짜다`() {
        val soon = insertRoomStartingIn(Duration.ofHours(2))

        val todayBefore = InterviewRoomPolicy.today(Instant.now())
        val ids = idsOf(list(member, "INTERVIEWEE").andExpect { status { isOk() } })
        val todayAfter = InterviewRoomPolicy.today(Instant.now())

        // 호출 중에 한국 날짜가 바뀌었으면 기대값을 정할 수 없어서 건너뛴다
        assumeTrue(todayBefore == todayAfter)
        // 기대 날짜는 저장된 시작 시각으로 계산한다
        val storedStart =
            jdbc.queryForObject(
                "SELECT starts_at FROM interview_room WHERE id = ?",
                java.time.OffsetDateTime::class.java,
                soon,
            )!!
        val soonIsToday = dateOf(storedStart.toInstant()) == todayBefore
        assertThat(ids.contains(soon)).isEqualTo(soonIsToday)
    }

    @Test
    fun `목록 항목은 자리 수를 정원과 남은 자리로 준다 - 취소와 탈퇴 예약은 세지 않는다`() {
        val day = dateOf(daysLater(30))
        val id = createId(body(startsAt = kst(day, 10, 0), opensAt = past(), interviewee = 2, interviewer = 2))
        reserve(id, "INTERVIEWEE")
        reserve(id, "INTERVIEWEE", status = "CANCELED")
        reserve(id, "INTERVIEWER", status = "NO_SHOW")
        reserve(id, "INTERVIEWER", memberStatus = "WITHDRAWN")

        list(member, "INTERVIEWER", day).andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].id") { value(id) }
            jsonPath("$.items[0].seats.INTERVIEWEE.total") { value(2) }
            jsonPath("$.items[0].seats.INTERVIEWEE.remaining") { value(1) }
            jsonPath("$.items[0].seats.INTERVIEWER.total") { value(2) }
            jsonPath("$.items[0].seats.INTERVIEWER.remaining") { value(1) }
            jsonPath("$.items[0].myReservationId") { value(null) }
        }
    }

    @Test
    fun `방이 없으면 빈 목록`() {
        list(member, "INTERVIEWEE", dateOf(daysLater(30))).andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(0) }
        }
    }

    @Test
    fun `role이 없거나 모르는 값이거나 date 형식이 틀리면 400`() {
        mockMvc.get(ROOMS) { bearer(member) }.andExpect { status { isBadRequest() } }
        list(member, "OBSERVER").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        list(member, "interviewee").andExpect { status { isBadRequest() } }
        mockMvc
            .get(ROOMS) {
                bearer(member)
                param("role", "INTERVIEWEE")
                param("date", "2026-13-01")
            }.andExpect { status { isBadRequest() } }
        mockMvc
            .get(ROOMS) {
                bearer(member)
                param("role", "INTERVIEWEE")
                param("date", "12/03")
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("INVALID_REQUEST") }
            }
    }

    // 상세

    @Test
    fun `공개 전 방과 없는 방은 같은 404`() {
        val hidden = createId(body(opensAt = Instant.now().plus(Duration.ofDays(1)), startsAt = daysLater(3)))

        val a =
            detail(member, hidden)
                .andExpect { status { isNotFound() } }
                .andReturn()
                .response.contentAsString
        val b =
            detail(member, 99_999)
                .andExpect { status { isNotFound() } }
                .andReturn()
                .response.contentAsString

        fun field(
            body: String,
            name: String,
        ) = Regex("\"$name\":\"([^\"]*)\"").find(body)!!.groupValues[1]
        assertThat(field(a, "code")).isEqualTo("NOT_FOUND").isEqualTo(field(b, "code"))
        assertThat(field(a, "detail")).isEqualTo(field(b, "detail"))
    }

    @Test
    fun `취소된 방은 200이고 CANCELED다`() {
        val id = createId(body(opensAt = past()))
        cancel(id, admin).andExpect { status { isNoContent() } }

        detail(member, id).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CANCELED") }
        }
    }

    @Test
    fun `예약 시각이 지난 방은 20분간 WAITING, 그 뒤 IN_PROGRESS이고 50분 뒤 FINISHED다`() {
        val waiting = insertRoomStartingIn(Duration.ofMinutes(-10))
        val running = insertRoomStartingIn(Duration.ofMinutes(-25))
        val finished = insertRoomStartingIn(Duration.ofMinutes(-51))

        detail(member, waiting).andExpect { jsonPath("$.status") { value("WAITING") } }
        detail(member, running).andExpect { jsonPath("$.status") { value("IN_PROGRESS") } }
        detail(member, finished).andExpect { jsonPath("$.status") { value("FINISHED") } }
    }

    @Test
    fun `roomId가 숫자가 아니면 400`() {
        mockMvc.get("$ROOMS/abc") { bearer(member) }.andExpect { status { isBadRequest() } }
    }

    // 취소

    @Test
    fun `취소하면 204이고 다시 취소하면 409 ADMIN_ACTION_CONFLICT다`() {
        val id = createId(body())

        cancel(id, admin).andExpect { status { isNoContent() } }
        val first = canceledAt(id)
        cancel(id, admin).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("ADMIN_ACTION_CONFLICT") }
        }

        assertThat(first).isNotNull()
        assertThat(canceledAt(id)).isEqualTo(first)
        assertThat(roomCount()).isOne() // 지우지 않는다
    }

    @Test
    fun `시작 시각 이후의 방을 취소하면 409 RESERVATION_LOCKED`() {
        val id = insertRoomStartingIn(Duration.ofMinutes(-1))

        cancel(id, admin).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("RESERVATION_LOCKED") }
        }
        assertThat(canceledAt(id)).isNull()
    }

    @Test
    fun `없는 방을 취소하면 404`() {
        cancel(99999, admin).andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
    }

    // 도구

    private fun signup(email: String): String = tokenOf(mockMvc.post("/api/v1/auth/signup") { json(mockMvc.signupBody(email)) })

    private fun login(email: String): String = tokenOf(mockMvc.post("/api/v1/auth/login") { json(credentials(email)) })

    private fun credentials(email: String) = loginBody(email)

    private fun tokenOf(result: ResultActionsDsl): String {
        val body = result.andReturn().response.contentAsString
        return Regex("\"accessToken\":\"([^\"]+)\"").find(body)!!.groupValues[1]
    }

    private fun post(
        token: String,
        body: String,
    ): ResultActionsDsl =
        mockMvc.post(ADMIN_ROOMS) {
            bearer(token)
            json(body)
        }

    private fun cancel(
        id: Long,
        token: String,
    ): ResultActionsDsl =
        mockMvc.post("$ADMIN_ROOMS/$id/cancel") {
            bearer(token)
            json("""{"reason":"점검"}""")
        }

    private fun createId(body: String): Long {
        val response =
            post(admin, body)
                .andExpect { status { isCreated() } }
                .andReturn()
                .response.contentAsString
        return Regex("\"id\":(\\d+)").find(response)!!.groupValues[1].toLong()
    }

    private fun list(
        token: String,
        role: String,
        date: LocalDate? = null,
    ): ResultActionsDsl =
        mockMvc.get(ROOMS) {
            bearer(token)
            param("role", role)
            if (date != null) param("date", date.toString())
        }

    private fun listIds(
        date: LocalDate,
        role: String = "INTERVIEWEE",
    ): List<Long> = idsOf(list(member, role, date).andExpect { status { isOk() } })

    private fun idsOf(result: ResultActionsDsl): List<Long> {
        val body = result.andReturn().response.contentAsString
        // 항목의 id만 센다. 자리 수 안의 숫자와 섞이지 않도록 항목 맨 앞의 id를 본다
        return Regex("\\{\"id\":(\\d+),\"title\"").findAll(body).map { it.groupValues[1].toLong() }.toList()
    }

    private fun detail(
        token: String,
        id: Long,
    ): ResultActionsDsl = mockMvc.get("$ROOMS/$id") { bearer(token) }

    private fun roomCount(): Int = jdbc.queryForObject("SELECT count(*) FROM interview_room", Int::class.java)!!

    private fun canceledAt(id: Long): java.sql.Timestamp? =
        jdbc.queryForObject("SELECT canceled_at FROM interview_room WHERE id = $id", java.sql.Timestamp::class.java)

    /** 시작이 이미 지났거나 1시간 안인 방은 API로 만들 수 없어서 직접 넣는다 */
    private fun insertRoomStartingIn(offset: Duration): Long =
        jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES ('방', 'PERSONALITY', now() + (? * interval '1 second'), now() - interval '2 days', 2, 2, now(), now()) RETURNING id",
            Long::class.java,
            offset.seconds,
        )!!

    /** 방에 [role] 예약 하나를 직접 넣는다. 새 회원을 만들어서 붙인다 */
    private fun reserve(
        roomId: Long,
        role: String,
        status: String = "RESERVED",
        memberStatus: String = "ACTIVE",
    ) {
        val n = jdbc.queryForObject("SELECT count(*) FROM member", Int::class.java)!!
        val memberId =
            jdbc.queryForObject(
                "INSERT INTO member (email, password_hash, role, status, created_at, updated_at) " +
                    "VALUES ('m$n@example.com', '{bcrypt}h', 'MEMBER', '$memberStatus', now(), now()) RETURNING id",
                Long::class.java,
            )!!
        jdbc.update(
            "INSERT INTO reservation (room_id, member_id, role, status, cancel_reason, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, now(), now())",
            roomId,
            memberId,
            role,
            status,
            if (status == "CANCELED") "ROOM_CANCELED" else null,
        )
    }

    private fun MockHttpServletRequestDsl.bearer(token: String) {
        header(HttpHeaders.AUTHORIZATION, "Bearer $token")
    }

    private fun MockHttpServletRequestDsl.json(body: String) {
        contentType = MediaType.APPLICATION_JSON
        content = body
    }

    companion object {
        private const val ROOMS = "/api/v1/interview-rooms"
        private const val ADMIN_ROOMS = "/api/v1/admin/interview-rooms"

        /** [days]일 뒤 한국 날짜의 20:00 고정 슬롯 */
        private fun daysLater(days: Long): Instant =
            InterviewRoomPolicy
                .today(Instant.now())
                .plusDays(days)
                .atTime(20, 0)
                .atZone(InterviewRoomPolicy.ZONE)
                .toInstant()

        private fun past(): Instant = Instant.now().minusSeconds(60)

        private fun dateOf(instant: Instant): LocalDate = instant.atZone(InterviewRoomPolicy.ZONE).toLocalDate()

        private fun kst(
            date: LocalDate,
            hour: Int,
            minute: Int,
        ): Instant = date.atTime(LocalTime.of(hour, minute)).atZone(InterviewRoomPolicy.ZONE).toInstant()

        fun body(
            title: String = "인성면접 A룸",
            roomType: String = "PERSONALITY",
            startsAt: Instant = daysLater(3),
            interviewee: Int = 2,
            interviewer: Int = 2,
            opensAt: Instant? = null,
        ): String =
            """{"title":${q(title)},"roomType":"$roomType","startsAt":"$startsAt",""" +
                """"intervieweeSeats":$interviewee,"interviewerSeats":$interviewer""" +
                (opensAt?.let { ""","opensAt":"$it"""" } ?: "") + "}"

        private fun q(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

        @JvmStatic
        fun invalidBodies(): List<String> {
            val start = daysLater(3)
            return listOf(
                body(startsAt = Instant.now().minusSeconds(1)),
                body(interviewee = 0),
                body(interviewee = 3),
                body(interviewer = 0),
                body(interviewer = 3),
                body(startsAt = start.plusSeconds(60)),
                body(startsAt = start.plusSeconds(1800)),
                body(startsAt = start, opensAt = start),
                body(startsAt = start, opensAt = start.plusSeconds(1)),
                body(title = ""),
                body(title = "   "),
                body(title = "가".repeat(31)),
                body(title = "줄\n바꿈"),
                body(roomType = "TECH"),
                """{"roomType":"PERSONALITY","startsAt":"$start","intervieweeSeats":2,"interviewerSeats":2}""",
                """{"title":"t","startsAt":"$start","intervieweeSeats":2,"interviewerSeats":2}""",
                """{"title":"t","roomType":"PERSONALITY","intervieweeSeats":2,"interviewerSeats":2}""",
                """{"title":"t","roomType":"PERSONALITY","startsAt":"$start","interviewerSeats":2}""",
                """{"title":"t","roomType":"PERSONALITY","startsAt":"$start","intervieweeSeats":2}""",
                """{"title":"t","roomType":"PERSONALITY","startsAt":"내일","intervieweeSeats":2,"interviewerSeats":2}""",
                """{"title":"t","roomType":"PERSONALITY","startsAt":"$start","intervieweeSeats":"둘","interviewerSeats":2}""",
                "{",
                "",
            )
        }
    }
}
