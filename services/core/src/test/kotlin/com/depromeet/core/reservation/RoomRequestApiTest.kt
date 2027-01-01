package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.loginBody
import com.depromeet.core.reservation.domain.RoomRequestPolicy
import com.depromeet.core.signupBody
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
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
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * 설계: docs/design/reservation.md 「개설 요청」. 시각은 지금 기준 상대값이다.
 * 한도는 한국 시각 월요일 0시에 새로 세므로, 지난 주 요청은 주 시작 직전 시각으로 직접 넣는다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class RoomRequestApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private lateinit var member: String
    private lateinit var admin: String
    private var memberId = 0L

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE reservation, interview_room, room_request, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE",
        )
        member = signup("user@example.com")
        onboard("user@example.com")
        memberId = idOf("user@example.com")
        signup("admin@example.com")
        jdbc.update("UPDATE member SET role = 'ADMIN' WHERE email = 'admin@example.com'")
        admin = login("admin@example.com") // 역할은 토큰에 들어 있어서 바꾼 뒤 다시 로그인한다
    }

    // 인증·권한

    @Test
    fun `토큰 없이 부르면 4개 API 모두 401`() {
        listOf(
            mockMvc.post(REQUESTS) { json(body()) },
            mockMvc.get("$REQUESTS/quota"),
            mockMvc.get(ADMIN_REQUESTS),
            mockMvc.patch("$ADMIN_REQUESTS/1") { json("""{"status":"IN_REVIEW"}""") },
        ).forEach { it.andExpect { status { isUnauthorized() } } }
    }

    @Test
    fun `MEMBER 토큰은 운영자 API가 403 FORBIDDEN`() {
        listOf(
            mockMvc.get(ADMIN_REQUESTS) { bearer(member) },
            mockMvc.patch("$ADMIN_REQUESTS/1") {
                bearer(member)
                json("""{"status":"IN_REVIEW"}""")
            },
        ).forEach {
            it.andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value("FORBIDDEN") }
            }
        }
    }

    @Test
    fun `탈퇴한 회원의 토큰은 요청과 남은 횟수가 401 INVALID_TOKEN`() {
        mockMvc.delete("/api/v1/members/me") { bearer(member) }.andExpect { status { isNoContent() } }

        listOf(submit(member, body()), quota(member)).forEach {
            it.andExpect {
                status { isUnauthorized() }
                jsonPath("$.code") { value("INVALID_TOKEN") }
            }
        }
        assertThat(requestCount()).isZero()
    }

    // 접수

    @Test
    fun `접수하면 201과 RECEIVED 상태, 접수 뒤의 한도를 준다`() {
        val resetsAt = RoomRequestPolicy.resetsAt(Instant.now())
        submit(member, body()).andExpect {
            status { isCreated() }
            jsonPath("$.id") { isNumber() }
            jsonPath("$.status") { value("RECEIVED") }
            jsonPath("$.quota.used") { value(1) }
            jsonPath("$.quota.limit") { value(2) }
            jsonPath("$.quota.remaining") { value(1) }
            jsonPath("$.quota.resetsAt") { value(resetsAt.toString()) }
        }
        assertThat(requestCount()).isOne()
    }

    @Test
    fun `저장되는 값은 보낸 그대로이고 직군은 무시한다`() {
        val startsAt = startsIn(3)
        submit(
            member,
            """{"title":"디자인 직무 면접","startsAt":"$startsAt","reason":"첫 줄\n둘째 줄","jobCategory":"DESIGN"}""",
        ).andExpect { status { isCreated() } }

        val row = jdbc.queryForMap("SELECT member_id, title, reason, status, room_id FROM room_request")
        assertThat(row["member_id"]).isEqualTo(memberId)
        assertThat(row["title"]).isEqualTo("디자인 직무 면접")
        assertThat(row["reason"]).isEqualTo("첫 줄\n둘째 줄")
        assertThat(row["status"]).isEqualTo("RECEIVED")
        assertThat(row["room_id"]).isNull()
    }

    @Test
    fun `세 번째 요청은 409 ROOM_REQUEST_LIMIT_EXCEEDED이고 저장되지 않는다`() {
        submit(member, body()).andExpect { status { isCreated() } }
        submit(member, body()).andExpect {
            status { isCreated() }
            jsonPath("$.quota.remaining") { value(0) }
        }

        submit(member, body()).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("ROOM_REQUEST_LIMIT_EXCEEDED") }
        }
        assertThat(requestCount()).isEqualTo(2)
    }

    @Test
    fun `한도는 회원마다 따로 센다`() {
        repeat(2) { submit(member, body()).andExpect { status { isCreated() } } }

        val other = signup("other@example.com")
        onboard("other@example.com")
        submit(other, body()).andExpect {
            status { isCreated() }
            jsonPath("$.quota.used") { value(1) }
        }
    }

    @Test
    fun `입력이 틀려 거절된 요청은 한도에 들어가지 않는다`() {
        repeat(3) { submit(member, body(title = "")).andExpect { status { isBadRequest() } } }

        quota(member).andExpect {
            status { isOk() }
            jsonPath("$.used") { value(0) }
        }
        assertThat(requestCount()).isZero()
    }

    @Test
    fun `지난 주 요청은 이번 주 한도에 세지 않는다`() {
        insertRequest(createdAt = RoomRequestPolicy.weekStart(Instant.now()).minusSeconds(1))
        insertRequest(createdAt = RoomRequestPolicy.weekStart(Instant.now()).minusSeconds(1))

        quota(member).andExpect {
            status { isOk() }
            jsonPath("$.used") { value(0) }
            jsonPath("$.remaining") { value(2) }
        }
        submit(member, body()).andExpect { status { isCreated() } }
    }

    @Test
    fun `이번 주가 시작한 직후의 요청부터 센다`() {
        insertRequest(createdAt = RoomRequestPolicy.weekStart(Instant.now()))
        insertRequest(createdAt = RoomRequestPolicy.weekStart(Instant.now()))

        submit(member, body()).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("ROOM_REQUEST_LIMIT_EXCEEDED") }
        }
    }

    @Test
    fun `다음 주 시작 이후의 요청은 이번 주 남은 횟수에 세지 않는다`() {
        // 조회 중에 다음 주 월요일이 되어 요청이 커밋된 경우를 흉내 낸다
        val now = Instant.now() // 한 값에서 두 경계를 구해야 호출 사이에 월요일 0시가 지나도 두 행이 경계 양쪽에 놓인다
        insertRequest(createdAt = RoomRequestPolicy.weekStart(now))
        insertRequest(createdAt = RoomRequestPolicy.resetsAt(now))

        quota(member).andExpect {
            status { isOk() }
            jsonPath("$.used") { value(1) }
            jsonPath("$.remaining") { value(1) }
        }
    }

    @Test
    fun `동시에 보내도 한도 2회를 넘지 않는다`() {
        val executor =
            java.util.concurrent.Executors
                .newFixedThreadPool(6)
        try {
            val start = java.util.concurrent.CountDownLatch(1)
            val results =
                (1..6).map {
                    executor.submit<Int> {
                        start.await()
                        submit(member, body()).andReturn().response.status
                    }
                }
            start.countDown()
            val statuses = results.map { it.get() }

            assertThat(statuses.count { it == 201 }).isEqualTo(2)
            assertThat(statuses.count { it == 409 }).isEqualTo(4)
            assertThat(requestCount()).isEqualTo(2)
        } finally {
            executor.shutdownNow()
        }
    }

    // 접수 검사

    @Test
    fun `온보딩 전 회원은 409 NOT_ONBOARDED`() {
        val fresh = signup("fresh@example.com")
        submit(fresh, body()).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("NOT_ONBOARDED") }
        }
        assertThat(requestCount()).isZero()
    }

    @Test
    fun `이용 제한 회원은 403 MEMBER_RESTRICTED`() {
        jdbc.update("UPDATE member SET status = 'RESTRICTED' WHERE id = ?", memberId)

        submit(member, body()).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("MEMBER_RESTRICTED") }
        }
        assertThat(requestCount()).isZero()
    }

    @Test
    fun `입력이 틀리면 온보딩 전이어도 400이 먼저다`() {
        val fresh = signup("fresh@example.com")
        submit(fresh, body(title = "")).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
    }

    @Test
    fun `온보딩 전이고 한도도 찼다면 온보딩 오류가 먼저다`() {
        val fresh = signup("fresh@example.com")
        val freshId = idOf("fresh@example.com")
        repeat(2) { insertRequest(memberId = freshId, createdAt = Instant.now()) }

        submit(fresh, body()).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("NOT_ONBOARDED") }
        }
    }

    @Test
    fun `이용 제한이고 한도도 찼다면 이용 제한 오류가 먼저다`() {
        repeat(2) { insertRequest(createdAt = Instant.now()) }
        jdbc.update("UPDATE member SET status = 'RESTRICTED' WHERE id = ?", memberId)

        submit(member, body()).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("MEMBER_RESTRICTED") }
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"startsAt":"%S","reason":"사유"}""",
            """{"title":"제목","reason":"사유"}""",
            """{"title":"제목","startsAt":"%S"}""",
            """{"title":"   ","startsAt":"%S","reason":"사유"}""",
            """{"title":"제목","startsAt":"%S","reason":"   "}""",
            """{"title":"제목","startsAt":"%S","reason":"사유\u0000"}""",
            """{"title":"제목","startsAt":"not-a-date","reason":"사유"}""",
        ],
    )
    fun `필드가 없거나 규칙을 어기면 400 INVALID_REQUEST`(template: String) {
        submit(member, template.replace("%S", startsIn(3).toString())).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        assertThat(requestCount()).isZero()
    }

    @Test
    fun `제목 31자와 사유 101자는 400이고 30자와 100자는 된다`() {
        submit(member, body(title = "가".repeat(31))).andExpect { status { isBadRequest() } }
        submit(member, body(reason = "가".repeat(101))).andExpect { status { isBadRequest() } }
        submit(member, body(title = "가".repeat(30), reason = "가".repeat(100))).andExpect { status { isCreated() } }
    }

    @Test
    fun `시작이 정각이 아니거나 지났거나 14일을 넘으면 400`() {
        val onTheHour = startsIn(3)
        listOf(
            onTheHour.plusSeconds(60 * 30), // 30분
            onTheHour.plusSeconds(1), // 1초
            onTheHour.plusNanos(1), // 나노초
            Instant.now().truncatedTo(ChronoUnit.HOURS), // 이미 지난 정각
            Instant
                .now()
                .truncatedTo(ChronoUnit.HOURS)
                .plus(Duration.ofDays(14))
                .plus(Duration.ofHours(2)), // 14일 초과
        ).forEach {
            submit(member, body(startsAt = it)).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("INVALID_REQUEST") }
            }
        }
        assertThat(requestCount()).isZero()
    }

    @Test
    fun `14일 뒤 정각 가운데 가장 늦은 시각은 받는다`() {
        val latest = Instant.now().plus(Duration.ofDays(14)).truncatedTo(ChronoUnit.HOURS)
        submit(member, body(startsAt = latest)).andExpect { status { isCreated() } }
    }

    // 남은 횟수

    @Test
    fun `요청이 없으면 0회 사용이고 초기화는 다음 월요일 0시`() {
        val before = RoomRequestPolicy.resetsAt(Instant.now())
        val result =
            quota(member)
                .andExpect { status { isOk() } }
                .andReturn()
                .response.contentAsString
        val after = RoomRequestPolicy.resetsAt(Instant.now())

        assertThat(result).contains("\"used\":0", "\"limit\":2", "\"remaining\":2")
        assertThat(setOf(before, after)).anySatisfy { assertThat(result).contains("\"resetsAt\":\"$it\"") }
    }

    @Test
    fun `남은 횟수는 접수 때마다 줄고 다 쓰면 0이다`() {
        submit(member, body()).andExpect { status { isCreated() } }
        quota(member).andExpect {
            jsonPath("$.used") { value(1) }
            jsonPath("$.remaining") { value(1) }
        }
        submit(member, body()).andExpect { status { isCreated() } }
        quota(member).andExpect {
            jsonPath("$.used") { value(2) }
            jsonPath("$.remaining") { value(0) }
        }
    }

    @Test
    fun `온보딩 전과 이용 제한 회원도 남은 횟수를 본다`() {
        val fresh = signup("fresh@example.com")
        quota(fresh).andExpect { status { isOk() } }

        jdbc.update("UPDATE member SET status = 'RESTRICTED' WHERE id = ?", memberId)
        quota(member).andExpect { status { isOk() } }
    }

    // 운영자 목록

    @Test
    fun `목록은 오래된 요청부터 주고 같은 시각이면 id 순이다`() {
        val t = Instant.now().minusSeconds(3600)
        val newest = insertRequest(title = "셋째", createdAt = t.plusSeconds(20))
        val oldest = insertRequest(title = "첫째", createdAt = t)
        val sameA = insertRequest(title = "둘째 가", createdAt = t.plusSeconds(10))
        val sameB = insertRequest(title = "둘째 나", createdAt = t.plusSeconds(10))

        val ids = idsOf(listAdmin())

        assertThat(ids).containsExactly(oldest, sameA, sameB, newest)
    }

    @Test
    fun `목록 항목은 요청 정보를 주고 요청자 정보는 없다`() {
        val id = insertRequest(title = "디자인 직무 면접", reason = "연습이 필요해요", createdAt = Instant.parse("2026-12-01T12:00:00Z"))

        listAdmin().andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].id") { value(id) }
            jsonPath("$.items[0].title") { value("디자인 직무 면접") }
            jsonPath("$.items[0].reason") { value("연습이 필요해요") }
            jsonPath("$.items[0].status") { value("RECEIVED") }
            jsonPath("$.items[0].createdAt") { value("2026-12-01T12:00:00Z") }
            jsonPath("$.items[0].startsAt") { isString() }
            jsonPath("$.items[0].memberId") { doesNotExist() }
        }
    }

    @Test
    fun `요청이 없으면 빈 배열이다`() {
        listAdmin().andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(0) }
        }
    }

    // 검토 시작

    @Test
    fun `검토를 시작하면 IN_REVIEW가 되고 다시 보내도 같은 상태다`() {
        val id = insertRequest()

        review(id).andExpect {
            status { isOk() }
            jsonPath("$.id") { value(id) }
            jsonPath("$.status") { value("IN_REVIEW") }
        }
        val updatedAt = updatedAtOf(id)

        review(id).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("IN_REVIEW") }
        }
        assertThat(updatedAtOf(id)).isEqualTo(updatedAt)
        assertThat(statusOf(id)).isEqualTo("IN_REVIEW")
    }

    @Test
    fun `이미 방이 열린 요청은 검토 API가 바꾸지 않고 OPENED를 돌려준다`() {
        val id = insertRequest()
        val roomId = createRoom(body = roomBody(roomRequestId = id))

        review(id).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("OPENED") }
        }
        assertThat(statusOf(id)).isEqualTo("OPENED")
        assertThat(roomIdOf(id)).isEqualTo(roomId)
    }

    @Test
    fun `IN_REVIEW 말고 다른 값이나 빠진 값은 400`() {
        val id = insertRequest()
        listOf("""{"status":"OPENED"}""", """{"status":"RECEIVED"}""", """{"status":"DONE"}""", """{}""").forEach {
            mockMvc
                .patch("$ADMIN_REQUESTS/$id") {
                    bearer(admin)
                    json(it)
                }.andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("INVALID_REQUEST") }
                }
        }
        assertThat(statusOf(id)).isEqualTo("RECEIVED")
    }

    @Test
    fun `없는 요청은 404`() {
        review(99999).andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
    }

    // 탈퇴

    @Test
    fun `탈퇴하면 그 회원의 요청이 모두 지워지고 다른 회원의 요청은 남는다`() {
        val otherId = signupAndIdOf("other@example.com")
        insertRequest(reason = "실명 김OO")
        insertRequest(reason = "또 다른 사유")
        val otherRequest = insertRequest(memberId = otherId)

        mockMvc.delete("/api/v1/members/me") { bearer(member) }.andExpect { status { isNoContent() } }

        assertThat(jdbc.queryForList("SELECT id FROM room_request", Long::class.java)).containsExactly(otherRequest)
        assertThat(jdbc.queryForList("SELECT reason FROM room_request", String::class.java)).doesNotContain("실명 김OO")
    }

    @Test
    fun `탈퇴한 회원의 요청은 운영자 목록에 나오지 않는다`() {
        val otherId = signupAndIdOf("other@example.com")
        insertRequest()
        val otherRequest = insertRequest(memberId = otherId)

        mockMvc.delete("/api/v1/members/me") { bearer(member) }.andExpect { status { isNoContent() } }

        assertThat(idsOf(listAdmin())).containsExactly(otherRequest)
    }

    @Test
    fun `이미 방이 열린 요청을 지워도 방은 남는다`() {
        val id = insertRequest()
        val roomId = createRoom(body = roomBody(roomRequestId = id))

        mockMvc.delete("/api/v1/members/me") { bearer(member) }.andExpect { status { isNoContent() } }

        assertThat(requestCount()).isZero()
        assertThat(jdbc.queryForList("SELECT id FROM interview_room", Long::class.java)).containsExactly(roomId)
    }

    @Test
    fun `탈퇴한 회원의 요청을 연결하려 하면 404이고 방이 만들어지지 않는다`() {
        val id = insertRequest()
        mockMvc.delete("/api/v1/members/me") { bearer(member) }.andExpect { status { isNoContent() } }

        postRoom(roomBody(roomRequestId = id)).andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
        assertThat(roomCount()).isZero()
    }

    // 방 등록에 요청 연결

    @Test
    fun `요청을 연결해 방을 등록하면 요청이 OPENED가 되고 방이 붙는다`() {
        val id = insertRequest()

        val roomId = createRoom(body = roomBody(roomRequestId = id))

        assertThat(statusOf(id)).isEqualTo("OPENED")
        assertThat(roomIdOf(id)).isEqualTo(roomId)
        assertThat(roomCount()).isOne()
    }

    @Test
    fun `검토 중인 요청도 연결할 수 있다`() {
        val id = insertRequest()
        review(id).andExpect { status { isOk() } }

        val roomId = createRoom(body = roomBody(roomRequestId = id))

        assertThat(statusOf(id)).isEqualTo("OPENED")
        assertThat(roomIdOf(id)).isEqualTo(roomId)
    }

    @Test
    fun `없는 요청을 연결하면 404이고 방도 만들어지지 않는다`() {
        postRoom(roomBody(roomRequestId = 99999)).andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
        assertThat(roomCount()).isZero()
    }

    @Test
    fun `이미 방이 열린 요청을 다시 연결하면 409이고 방이 늘지 않는다`() {
        val id = insertRequest()
        val roomId = createRoom(body = roomBody(roomRequestId = id))

        postRoom(roomBody(roomRequestId = id)).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("ROOM_REQUEST_ALREADY_OPENED") }
        }
        assertThat(roomCount()).isOne()
        assertThat(roomIdOf(id)).isEqualTo(roomId)
    }

    @Test
    fun `방 입력이 틀리면 400이고 요청은 그대로다`() {
        val id = insertRequest()

        postRoom(roomBody(roomRequestId = id, title = "")).andExpect { status { isBadRequest() } }

        assertThat(statusOf(id)).isEqualTo("RECEIVED")
        assertThat(roomIdOf(id)).isNull()
        assertThat(roomCount()).isZero()
    }

    @Test
    fun `요청 없이 방을 등록하는 기존 흐름은 그대로다`() {
        createRoom(body = roomBody())

        assertThat(roomCount()).isOne()
    }

    @Test
    fun `같은 요청을 동시에 연결해도 방은 하나만 만들어진다`() {
        val id = insertRequest()
        val executor =
            java.util.concurrent.Executors
                .newFixedThreadPool(4)
        try {
            val start = java.util.concurrent.CountDownLatch(1)
            val results =
                (1..4).map {
                    executor.submit<Int> {
                        start.await()
                        postRoom(roomBody(roomRequestId = id)).andReturn().response.status
                    }
                }
            start.countDown()
            val statuses = results.map { it.get() }

            assertThat(statuses.count { it == 201 }).isOne()
            assertThat(statuses.count { it == 409 }).isEqualTo(3)
            assertThat(roomCount()).isOne()
        } finally {
            executor.shutdownNow()
        }
    }

    // 도구

    private fun submit(
        token: String,
        body: String,
    ): ResultActionsDsl =
        mockMvc.post(REQUESTS) {
            bearer(token)
            json(body)
        }

    private fun quota(token: String): ResultActionsDsl = mockMvc.get("$REQUESTS/quota") { bearer(token) }

    private fun listAdmin(): ResultActionsDsl = mockMvc.get(ADMIN_REQUESTS) { bearer(admin) }

    private fun review(id: Long): ResultActionsDsl =
        mockMvc.patch("$ADMIN_REQUESTS/$id") {
            bearer(admin)
            json("""{"status":"IN_REVIEW"}""")
        }

    private fun postRoom(body: String): ResultActionsDsl =
        mockMvc.post(ADMIN_ROOMS) {
            bearer(admin)
            json(body)
        }

    private fun createRoom(body: String): Long {
        val response =
            postRoom(body)
                .andExpect { status { isCreated() } }
                .andReturn()
                .response.contentAsString
        return Regex("\"id\":(\\d+)").find(response)!!.groupValues[1].toLong()
    }

    private fun idsOf(result: ResultActionsDsl): List<Long> {
        val body = result.andReturn().response.contentAsString
        return Regex("\\{\"id\":(\\d+),\"title\"").findAll(body).map { it.groupValues[1].toLong() }.toList()
    }

    private fun requestCount(): Int = jdbc.queryForObject("SELECT count(*) FROM room_request", Int::class.java)!!

    private fun roomCount(): Int = jdbc.queryForObject("SELECT count(*) FROM interview_room", Int::class.java)!!

    private fun statusOf(id: Long): String = jdbc.queryForObject("SELECT status FROM room_request WHERE id = ?", String::class.java, id)!!

    private fun roomIdOf(id: Long): Long? =
        jdbc.queryForObject("SELECT room_id FROM room_request WHERE id = ?", Long::class.javaObjectType, id)

    private fun updatedAtOf(id: Long): java.sql.Timestamp =
        jdbc.queryForObject("SELECT updated_at FROM room_request WHERE id = ?", java.sql.Timestamp::class.java, id)!!

    private fun idOf(email: String): Long = jdbc.queryForObject("SELECT id FROM member WHERE email = ?", Long::class.java, email)!!

    private fun onboard(email: String) {
        jdbc.update(
            "UPDATE member SET nickname = ?, avatar_id = 1, career_level = 'UNDER_1Y' WHERE email = ?",
            email.substringBefore('@'),
            email,
        )
    }

    /** 회원이 낸 요청을 직접 넣는다. 한도와 목록 순서처럼 시각이 중요한 검사에 쓴다 */
    private fun insertRequest(
        memberId: Long = this.memberId,
        title: String = "요청",
        reason: String = "사유",
        createdAt: Instant = Instant.now(),
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO room_request (member_id, title, starts_at, reason, status, created_at, updated_at) " +
                "VALUES (?, ?, now() + interval '3 days', ?, 'RECEIVED', ?, ?) RETURNING id",
            Long::class.java,
            memberId,
            title,
            reason,
            java.sql.Timestamp.from(createdAt),
            java.sql.Timestamp.from(createdAt),
        )!!

    private fun signupAndIdOf(email: String): Long {
        signup(email)
        return idOf(email)
    }

    private fun signup(email: String): String = tokenOf(mockMvc.post("/api/v1/auth/signup") { json(mockMvc.signupBody(email)) })

    private fun login(email: String): String = tokenOf(mockMvc.post("/api/v1/auth/login") { json(credentials(email)) })

    private fun credentials(email: String) = loginBody(email)

    private fun tokenOf(result: ResultActionsDsl): String {
        val body = result.andReturn().response.contentAsString
        return Regex("\"accessToken\":\"([^\"]+)\"").find(body)!!.groupValues[1]
    }

    private fun MockHttpServletRequestDsl.bearer(token: String) {
        header(HttpHeaders.AUTHORIZATION, "Bearer $token")
    }

    private fun MockHttpServletRequestDsl.json(body: String) {
        contentType = MediaType.APPLICATION_JSON
        content = body
    }

    companion object {
        private const val REQUESTS = "/api/v1/room-requests"
        private const val ADMIN_REQUESTS = "/api/v1/admin/room-requests"
        private const val ADMIN_ROOMS = "/api/v1/admin/interview-rooms"

        /** 지금부터 [days]일 뒤의 정각. 14일 이내의 값이다 */
        private fun startsIn(days: Long): Instant = Instant.now().plus(Duration.ofDays(days)).truncatedTo(ChronoUnit.HOURS)

        fun body(
            title: String = "디자인 직무 면접",
            startsAt: Instant = startsIn(3),
            reason: String = "디자인 직무 면접 연습이 필요해요",
        ) = """{"title":"$title","startsAt":"$startsAt","reason":"$reason"}"""

        fun roomBody(
            title: String = "인성면접 A룸",
            roomRequestId: Long? = null,
        ): String {
            val startsAt =
                com.depromeet.core.reservation.domain.InterviewRoomPolicy
                    .today(Instant.now())
                    .plusDays(3)
                    .atTime(20, 0)
                    .atZone(com.depromeet.core.reservation.domain.InterviewRoomPolicy.ZONE)
                    .toInstant()
            val link = if (roomRequestId != null) ""","roomRequestId":$roomRequestId""" else ""
            return """{"title":"$title","roomType":"PERSONALITY","startsAt":"$startsAt","intervieweeSeats":2,"interviewerSeats":2$link}"""
        }
    }
}
