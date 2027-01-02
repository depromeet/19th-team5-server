package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.insertReserveTicket
import com.depromeet.core.loginBody
import com.depromeet.core.signupBody
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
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
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant

/**
 * 설계: docs/design/reservation.md 「예약과 면접권 · 테스트」. 시각은 지금 기준 상대값이다.
 * 시작 1시간 전 정각 같은 정확한 경계는 시각을 고정한 ReservationBoundaryTest가 본다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class ReservationApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    /** 온보딩을 마치고 경험을 하나 등록한 회원. 면접자로 예약할 수 있다 */
    private lateinit var ready: String
    private var readyId = 0L

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE reservation, interview_room, experience, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE",
        )
        ready = signup("ready@example.com")
        onboard(ready)
        addExperience(ready)
        readyId = memberId("ready@example.com")
    }

    // 인증

    @Test
    fun `토큰 없이 부르면 4개 API 모두 401`() {
        listOf(
            mockMvc.post(RESERVATIONS) { json("""{"roomId":1,"role":"INTERVIEWEE"}""") },
            mockMvc.get(RESERVATIONS),
            mockMvc.get("$RESERVATIONS/1"),
            mockMvc.delete("$RESERVATIONS/1"),
        ).forEach { it.andExpect { status { isUnauthorized() } } }
    }

    @Test
    fun `MEMBER 역할이 없는 토큰은 4개 API 모두 403 FORBIDDEN`() {
        signup("admin@example.com")
        jdbc.update("UPDATE member SET role = 'ADMIN' WHERE email = 'admin@example.com'")
        val admin = login("admin@example.com") // 역할은 토큰에 들어 있어서 바꾼 뒤 다시 로그인한다

        listOf(
            mockMvc.post(RESERVATIONS) {
                bearer(admin)
                json("""{"roomId":1,"role":"INTERVIEWEE"}""")
            },
            mockMvc.get(RESERVATIONS) { bearer(admin) },
            mockMvc.get("$RESERVATIONS/1") { bearer(admin) },
            mockMvc.delete("$RESERVATIONS/1") { bearer(admin) },
        ).forEach {
            it.andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value("FORBIDDEN") }
            }
        }
    }

    @Test
    fun `탈퇴한 회원의 토큰은 4개 API 모두 401 INVALID_TOKEN`() {
        val room = insertRoom()
        val id = reserve(ready, room, "INTERVIEWEE")
        mockMvc.delete("/api/v1/members/me") { bearer(ready) }.andExpect { status { isNoContent() } }

        listOf(
            create(ready, room, "INTERVIEWER"),
            mockMvc.get(RESERVATIONS) { bearer(ready) },
            mockMvc.get("$RESERVATIONS/$id") { bearer(ready) },
            mockMvc.delete("$RESERVATIONS/$id") { bearer(ready) },
        ).forEach {
            it.andExpect {
                status { isUnauthorized() }
                jsonPath("$.code") { value("INVALID_TOKEN") }
            }
        }
    }

    // 예약

    @Test
    fun `면접자 예약은 201과 Location, 예약 상세를 주고 면접권 1장을 쓴다`() {
        val startsAt = daysLater(3)
        val room = insertRoom(startsAt)

        val response =
            create(ready, room, "INTERVIEWEE")
                .andExpect {
                    status { isCreated() }
                    header { string("Location", org.hamcrest.Matchers.matchesPattern("/api/v1/reservations/\\d+")) }
                    jsonPath("$.status") { value("RESERVED") }
                    jsonPath("$.cancelReason") { value(null) }
                    jsonPath("$.role") { value("INTERVIEWEE") }
                    jsonPath("$.room.id") { value(room) }
                    jsonPath("$.room.title") { value("인성면접 A룸") }
                    jsonPath("$.room.status") { value("OPEN") }
                    jsonPath("$.ticketReward") { value(0) }
                    jsonPath("$.waitingRoomOpensAt") { value(startsAt.toString()) }
                    jsonPath("$.cancelableUntil") { value(startsAt.minusSeconds(60 * 60).toString()) }
                    jsonPath("$.room.endsAt") { value(startsAt.plusSeconds(50 * 60).toString()) }
                }.andReturn()
                .response

        val id = idOf(response.contentAsString)
        assertThat(response.getHeader("Location")).isEqualTo("/api/v1/reservations/$id")
        assertThat(balance(ready)).isEqualTo(1)
        assertThat(reservationCount()).isEqualTo(1)
    }

    @Test
    fun `면접관은 면접권 0장이어도 서류가 없어도 예약되고 면접권을 쓰지 않는다`() {
        val bare = signup("bare@example.com")
        onboard(bare, nickname = "빈")
        val room = insertRoom()

        create(bare, room, "INTERVIEWER").andExpect {
            status { isCreated() }
            jsonPath("$.role") { value("INTERVIEWER") }
            jsonPath("$.ticketReward") { value(1) }
        }

        assertThat(balance(bare)).isEqualTo(2)
    }

    @Test
    fun `잔액이 0장인 회원도 면접관으로는 예약되고 잔액은 0장 그대로다`() {
        val room1 = insertRoom(startsAt = daysLater(3))
        val room2 = insertRoom(startsAt = daysLater(4))
        val room3 = insertRoom(startsAt = daysLater(5))
        reserve(ready, room1, "INTERVIEWEE")
        reserve(ready, room2, "INTERVIEWEE")
        assertThat(balance(ready)).isZero()
        create(ready, room3, "INTERVIEWEE").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("NOT_ENOUGH_TICKETS") }
        }

        val room4 = insertRoom(startsAt = daysLater(6))
        create(ready, room4, "INTERVIEWER").andExpect {
            status { isCreated() }
            jsonPath("$.role") { value("INTERVIEWER") }
        }

        assertThat(balance(ready)).isZero()
    }

    @Test
    fun `가입한 회원의 면접권은 2장이다`() {
        assertThat(balance(ready)).isEqualTo(2)
    }

    @Test
    fun `필드가 없거나 모르는 역할이면 400 INVALID_REQUEST`() {
        val room = insertRoom()

        listOf(
            """{"role":"INTERVIEWEE"}""",
            """{"roomId":$room}""",
            """{"roomId":$room,"role":"OBSERVER"}""",
            """{"roomId":"가","role":"INTERVIEWEE"}""",
            """{}""",
        ).forEach { body ->
            mockMvc
                .post(RESERVATIONS) {
                    bearer(ready)
                    json(body)
                }.andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("INVALID_REQUEST") }
                }
        }
        assertThat(reservationCount()).isZero()
    }

    @Test
    fun `온보딩 전이면 409 NOT_ONBOARDED`() {
        val fresh = signup("fresh@example.com")

        create(fresh, insertRoom(), "INTERVIEWER").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("NOT_ONBOARDED") }
        }
    }

    @Test
    fun `이용 제한 회원은 403 MEMBER_RESTRICTED이고 조회와 본인 취소는 된다`() {
        val room = insertRoom()
        val id = reserve(ready, room, "INTERVIEWER")
        jdbc.update("UPDATE member SET status = 'RESTRICTED' WHERE id = $readyId")

        create(ready, insertRoom(daysLater(4)), "INTERVIEWER").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("MEMBER_RESTRICTED") }
        }
        mockMvc.get("$RESERVATIONS/$id") { bearer(ready) }.andExpect { status { isOk() } }
        mockMvc.delete("$RESERVATIONS/$id") { bearer(ready) }.andExpect { status { isNoContent() } }
    }

    @Test
    fun `없는 방과 공개 전 방은 같은 404`() {
        val unopened = insertRoom(opensAt = Instant.now().plus(Duration.ofDays(1)))

        listOf(999L, unopened).forEach {
            create(ready, it, "INTERVIEWER").andExpect {
                status { isNotFound() }
                jsonPath("$.code") { value("NOT_FOUND") }
            }
        }
    }

    @Test
    fun `취소된 방, 시작한 방, 시작 1시간 안의 방은 409 RESERVATION_LOCKED`() {
        val canceled = insertRoom(canceled = true)
        val started = insertRoom(Instant.now().minusSeconds(60))
        val within = insertRoom(Instant.now().plus(Duration.ofMinutes(59)))

        listOf(canceled, started, within).forEach {
            create(ready, it, "INTERVIEWER").andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("RESERVATION_LOCKED") }
            }
        }
        assertThat(reservationCount()).isZero()
    }

    @Test
    fun `시작 1시간 하고 1분 전의 방은 예약된다`() {
        create(ready, insertRoom(Instant.now().plus(Duration.ofMinutes(61))), "INTERVIEWER").andExpect { status { isCreated() } }
    }

    @Test
    fun `같은 방에 다시 예약하면 409 ALREADY_RESERVED이고 역할이 달라도 같다`() {
        val room = insertRoom()
        reserve(ready, room, "INTERVIEWEE")

        listOf("INTERVIEWEE", "INTERVIEWER").forEach {
            create(ready, room, it).andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("ALREADY_RESERVED") }
            }
        }
        assertThat(balance(ready)).isEqualTo(1)
    }

    @Test
    fun `시작이 50분 안에 있는 다른 방은 겹쳐서 409이고 50분 차이(끝 시각 정각에 시작)는 통과한다`() {
        val start = daysLater(3)
        reserve(ready, insertRoom(start), "INTERVIEWER")

        for (offset in listOf(Duration.ofSeconds(2999), Duration.ofSeconds(-2999), Duration.ZERO)) {
            create(ready, insertRoom(start.plus(offset)), "INTERVIEWER").andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("ALREADY_RESERVED") }
            }
        }
        create(ready, insertRoom(start.plus(Duration.ofMinutes(50))), "INTERVIEWER").andExpect { status { isCreated() } }
        create(ready, insertRoom(start.minus(Duration.ofMinutes(50))), "INTERVIEWER").andExpect { status { isCreated() } }
    }

    @Test
    fun `취소한 예약은 겹침으로 세지 않는다`() {
        val room = insertRoom()
        val id = reserve(ready, room, "INTERVIEWEE")
        mockMvc.delete("$RESERVATIONS/$id") { bearer(ready) }.andExpect { status { isNoContent() } }

        create(ready, room, "INTERVIEWEE").andExpect {
            status { isCreated() }
            jsonPath("$.id") { value(org.hamcrest.Matchers.not(id.toInt())) }
        }
    }

    @Test
    fun `자리가 없으면 409 ROOM_FULL - 다른 역할은 된다`() {
        val room = insertRoom(interviewee = 1, interviewer = 1)
        fill(room, "INTERVIEWEE", 1)

        create(ready, room, "INTERVIEWEE").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("ROOM_FULL") }
        }
        create(ready, room, "INTERVIEWER").andExpect { status { isCreated() } }
    }

    @Test
    fun `취소된 예약과 탈퇴한 회원의 예약은 자리를 차지하지 않는다`() {
        val room = insertRoom(interviewee = 1, interviewer = 1)
        fill(room, "INTERVIEWEE", 1, status = "CANCELED")
        fill(room, "INTERVIEWER", 1, memberStatus = "WITHDRAWN")

        create(ready, room, "INTERVIEWEE").andExpect { status { isCreated() } }
    }

    @Test
    fun `경험이 없는 면접자는 409 PROFILE_INCOMPLETE와 requiredOneOf`() {
        val noDocs = signup("nodocs@example.com")
        onboard(noDocs, nickname = "빈서류")

        create(noDocs, insertRoom(), "INTERVIEWEE").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("PROFILE_INCOMPLETE") }
            jsonPath("$.requiredOneOf[0]") { value("EXPERIENCE") }
            jsonPath("$.requiredOneOf[1]") { value("COVER_LETTER") }
            jsonPath("$.requiredOneOf[2]") { value("PORTFOLIO") }
            jsonPath("$.requiredOneOf.length()") { value(3) }
        }
    }

    @Test
    fun `완료된 포트폴리오만 있는 회원도 면접자로 예약된다`() {
        val onlyPortfolio = signup("portfolio@example.com")
        onboard(onlyPortfolio, nickname = "포폴만")
        insertPortfolio("portfolio@example.com", status = "COMPLETE")

        create(onlyPortfolio, insertRoom(), "INTERVIEWEE").andExpect { status { isCreated() } }
    }

    @Test
    fun `업로드 중인 포트폴리오만 있으면 서류가 없는 것으로 본다`() {
        val pendingOnly = signup("pending@example.com")
        onboard(pendingOnly, nickname = "업로드중")
        insertPortfolio("pending@example.com", status = "PENDING")

        create(pendingOnly, insertRoom(), "INTERVIEWEE").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("PROFILE_INCOMPLETE") }
        }
    }

    @Test
    fun `면접관은 서류가 없어도 예약된다`() {
        val noDocs = signup("interviewer-nodocs@example.com")
        onboard(noDocs, nickname = "면접관")

        create(noDocs, insertRoom(), "INTERVIEWER").andExpect { status { isCreated() } }
    }

    private fun insertPortfolio(
        email: String,
        status: String,
    ) {
        jdbc.update(
            """
            INSERT INTO portfolio (member_id, file_name, size_bytes, object_key, status, expires_at, created_at, completed_at)
            SELECT id, 'a.pdf', 1000, 'portfolios/' || id || '/' || gen_random_uuid() || '.pdf', ?,
                   now() + interval '15 minutes', now(), CASE WHEN ? = 'COMPLETE' THEN now() END
            FROM member WHERE email = ?
            """,
            status,
            status,
            email,
        )
    }

    @Test
    fun `자소서만 있는 회원도 면접자로 예약된다`() {
        val onlyLetter = signup("letter@example.com")
        onboard(onlyLetter, nickname = "자소서만")
        mockMvc
            .post("/api/v1/members/me/cover-letters") {
                bearer(onlyLetter)
                json("""{"title":"지원 동기","content":"자유롭게 쓴 자기소개서"}""")
            }.andExpect { status { isCreated() } }

        create(onlyLetter, insertRoom(), "INTERVIEWEE").andExpect { status { isCreated() } }
    }

    @Test
    fun `면접권이 0장인 면접자는 409 NOT_ENOUGH_TICKETS`() {
        reserve(ready, insertRoom(daysLater(3)), "INTERVIEWEE")
        reserve(ready, insertRoom(daysLater(4)), "INTERVIEWEE")
        assertThat(balance(ready)).isZero()

        create(ready, insertRoom(daysLater(5)), "INTERVIEWEE").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("NOT_ENOUGH_TICKETS") }
        }
    }

    @Test
    fun `여러 조건이 겹치면 순서가 앞선 오류 하나만 준다`() {
        val noDocs = signup("nodocs@example.com")
        onboard(noDocs, nickname = "빈서류")
        val full = insertRoom(interviewee = 1)
        fill(full, "INTERVIEWEE", 1)

        // 자리 없음 + 서류 없음 → ROOM_FULL
        create(noDocs, full, "INTERVIEWEE").andExpect { jsonPath("$.code") { value("ROOM_FULL") } }

        // 서류 없음 + 면접권 0장 → PROFILE_INCOMPLETE
        val noDocsId = memberId("nodocs@example.com")
        for (days in listOf(3L, 4L)) {
            val id =
                jdbc.queryForObject(
                    "INSERT INTO reservation (room_id, member_id, role, status, created_at, updated_at) VALUES (?, ?, 'INTERVIEWEE', 'ATTENDED', now(), now()) RETURNING id",
                    Long::class.java,
                    insertRoom(daysLater(days)),
                    noDocsId,
                )!!
            jdbc.insertReserveTicket(id)
        }
        assertThat(balance(noDocs)).isZero()
        create(noDocs, insertRoom(daysLater(6)), "INTERVIEWEE").andExpect { jsonPath("$.code") { value("PROFILE_INCOMPLETE") } }

        // 취소된 방 + 이미 예약 → RESERVATION_LOCKED가 ALREADY_RESERVED보다 앞선다
        val room = insertRoom(daysLater(8))
        reserve(ready, room, "INTERVIEWEE")
        jdbc.update("UPDATE interview_room SET canceled_at = now(), cancel_reason = 'OPERATOR' WHERE id = $room")
        create(ready, room, "INTERVIEWEE").andExpect { jsonPath("$.code") { value("RESERVATION_LOCKED") } }
    }

    // 내 예약

    @Test
    fun `내 예약 목록은 방 시작 시각 순이고 status로 거른다`() {
        val later = reserve(ready, insertRoom(daysLater(5)), "INTERVIEWER")
        val sooner = reserve(ready, insertRoom(daysLater(3)), "INTERVIEWER")
        val canceled = reserve(ready, insertRoom(daysLater(4)), "INTERVIEWER")
        mockMvc.delete("$RESERVATIONS/$canceled") { bearer(ready) }.andExpect { status { isNoContent() } }

        assertThat(idsOf(mockMvc.get(RESERVATIONS) { bearer(ready) })).containsExactly(sooner, canceled, later)
        assertThat(
            idsOf(
                mockMvc.get(RESERVATIONS) {
                    bearer(ready)
                    param("status", "RESERVED")
                },
            ),
        ).containsExactly(sooner, later)
        assertThat(
            idsOf(
                mockMvc.get(RESERVATIONS) {
                    bearer(ready)
                    param("status", "CANCELED")
                },
            ),
        ).containsExactly(canceled)
        mockMvc
            .get(RESERVATIONS) {
                bearer(ready)
                param("status", "WAITING")
            }.andExpect { status { isBadRequest() } }
    }

    @Test
    fun `내 예약의 방에 역할별 자리가 정원과 남은 자리로 나온다`() {
        val room = insertRoom(interviewee = 2, interviewer = 2)
        val mine = reserve(ready, room, "INTERVIEWER")

        mockMvc.get("$RESERVATIONS/$mine") { bearer(ready) }.andExpect {
            status { isOk() }
            jsonPath("$.room.interviewerSeats.total") { value(2) }
            jsonPath("$.room.interviewerSeats.remaining") { value(1) }
            jsonPath("$.room.intervieweeSeats.total") { value(2) }
            jsonPath("$.room.intervieweeSeats.remaining") { value(2) }
        }
        mockMvc.get(RESERVATIONS) { bearer(ready) }.andExpect {
            jsonPath("$.items[0].room.interviewerSeats.total") { value(2) }
            jsonPath("$.items[0].room.interviewerSeats.remaining") { value(1) }
        }
    }

    @Test
    fun `예약이 없으면 빈 목록이고 남의 예약은 보이지 않는다`() {
        val other = signup("other@example.com")
        onboard(other, nickname = "남")
        reserve(other, insertRoom(), "INTERVIEWER")

        mockMvc.get(RESERVATIONS) { bearer(ready) }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(0) }
        }
    }

    @Test
    fun `예약 상세는 남의 예약과 없는 예약이 같은 404`() {
        val other = signup("other@example.com")
        onboard(other, nickname = "남")
        val othersId = reserve(other, insertRoom(), "INTERVIEWER")

        listOf(othersId, 999L).forEach {
            mockMvc.get("$RESERVATIONS/$it") { bearer(ready) }.andExpect {
                status { isNotFound() }
                jsonPath("$.code") { value("NOT_FOUND") }
            }
        }
    }

    // 취소

    @Test
    fun `면접자 예약을 취소하면 204이고 면접권이 돌아온다`() {
        val id = reserve(ready, insertRoom(), "INTERVIEWEE")
        assertThat(balance(ready)).isEqualTo(1)

        mockMvc.delete("$RESERVATIONS/$id") { bearer(ready) }.andExpect { status { isNoContent() } }

        assertThat(balance(ready)).isEqualTo(2)
        mockMvc.get("$RESERVATIONS/$id") { bearer(ready) }.andExpect {
            jsonPath("$.status") { value("CANCELED") }
            jsonPath("$.cancelReason") { value("MEMBER") }
        }
        val history =
            jdbc.queryForList(
                "SELECT type || ' ' || amount || ' ' || coalesce(reservation_id::text, '-') FROM ticket_transaction WHERE member_id = ? ORDER BY id",
                String::class.java,
                readyId,
            )
        assertThat(history).containsExactly("SIGNUP 2 -", "RESERVE -1 $id", "REFUND 1 $id")
    }

    @Test
    fun `이미 취소된 예약을 다시 취소해도 204이고 환불은 한 번뿐이다`() {
        val id = reserve(ready, insertRoom(), "INTERVIEWEE")

        repeat(3) { mockMvc.delete("$RESERVATIONS/$id") { bearer(ready) }.andExpect { status { isNoContent() } } }

        assertThat(balance(ready)).isEqualTo(2)
    }

    @Test
    fun `남의 예약과 없는 예약을 취소하면 404`() {
        val other = signup("other@example.com")
        onboard(other, nickname = "남")
        val othersId = reserve(other, insertRoom(), "INTERVIEWER")

        listOf(othersId, 999L).forEach {
            mockMvc.delete("$RESERVATIONS/$it") { bearer(ready) }.andExpect { status { isNotFound() } }
        }
        assertThat(statusOf(othersId)).isEqualTo("RESERVED")
    }

    @Test
    fun `시작 1시간 안에는 취소할 수 없다 - 409 RESERVATION_LOCKED`() {
        val room = insertRoom(daysLater(3))
        val id = reserve(ready, room, "INTERVIEWEE")
        jdbc.update(
            "UPDATE interview_room SET starts_at = now() + interval '59 minutes', opens_at = now() - interval '2 days' WHERE id = $room",
        )

        mockMvc.delete("$RESERVATIONS/$id") { bearer(ready) }.andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("RESERVATION_LOCKED") }
        }
        assertThat(statusOf(id)).isEqualTo("RESERVED")
        assertThat(balance(ready)).isEqualTo(1)
    }

    @Test
    fun `취소한 뒤 같은 방을 다시 예약하면 새 예약 ID가 생긴다`() {
        val room = insertRoom()
        val first = reserve(ready, room, "INTERVIEWEE")
        mockMvc.delete("$RESERVATIONS/$first") { bearer(ready) }.andExpect { status { isNoContent() } }

        val second = reserve(ready, room, "INTERVIEWEE")

        assertThat(second).isNotEqualTo(first)
        assertThat(balance(ready)).isEqualTo(1)
    }

    // 방 취소 연결

    @Test
    fun `운영자가 방을 취소하면 예약이 모두 ROOM_CANCELED가 되고 면접자의 면접권이 돌아온다`() {
        val other = signup("other@example.com")
        onboard(other, nickname = "남")
        val room = insertRoom()
        val interviewee = reserve(ready, room, "INTERVIEWEE")
        val interviewer = reserve(other, room, "INTERVIEWER")
        val unrelated = reserve(ready, insertRoom(daysLater(4)), "INTERVIEWER")
        assertThat(balance(ready)).isEqualTo(1)

        cancelRoomAsAdmin(room)

        for (id in listOf(interviewee, interviewer)) {
            mockMvc.get("$RESERVATIONS/$id") { bearer(if (id == interviewee) ready else other) }.andExpect {
                jsonPath("$.status") { value("CANCELED") }
                jsonPath("$.cancelReason") { value("ROOM_CANCELED") }
                jsonPath("$.room.status") { value("CANCELED") }
            }
        }
        assertThat(balance(ready)).isEqualTo(2)
        assertThat(statusOf(unrelated)).isEqualTo("RESERVED")
    }

    @Test
    fun `방을 운영자가 먼저 취소했으면 본인 취소는 204이고 환불은 한 번뿐이다`() {
        val room = insertRoom()
        val id = reserve(ready, room, "INTERVIEWEE")
        cancelRoomAsAdmin(room)

        mockMvc.delete("$RESERVATIONS/$id") { bearer(ready) }.andExpect { status { isNoContent() } }

        assertThat(balance(ready)).isEqualTo(2)
    }

    // 방 목록·상세의 myReservationId

    @Test
    fun `방 목록과 상세에 내 예약 ID가 채워지고 취소하면 null이다`() {
        // 목록은 한국 날짜로 자르므로 같은 한국 날짜의 10시와 14시로 방을 둔다
        val day =
            Instant
                .now()
                .atZone(KOREA)
                .toLocalDate()
                .plusDays(3)
        val mine = insertRoom(day.atTime(10, 0).atZone(KOREA).toInstant())
        val notMine = insertRoom(day.atTime(14, 0).atZone(KOREA).toInstant())
        val id = reserve(ready, mine, "INTERVIEWER")

        val listBody =
            mockMvc
                .get("/api/v1/interview-rooms") {
                    bearer(ready)
                    param("role", "INTERVIEWER")
                    param("date", day.toString())
                }.andReturn()
                .response.contentAsString
        assertThat(listBody).contains("\"myReservationId\":$id").contains("\"myReservationId\":null")
        mockMvc.get("/api/v1/interview-rooms/$mine") { bearer(ready) }.andExpect { jsonPath("$.myReservationId") { value(id.toInt()) } }
        mockMvc.get("/api/v1/interview-rooms/$notMine") { bearer(ready) }.andExpect { jsonPath("$.myReservationId") { value(null) } }

        mockMvc.delete("$RESERVATIONS/$id") { bearer(ready) }.andExpect { status { isNoContent() } }

        mockMvc.get("/api/v1/interview-rooms/$mine") { bearer(ready) }.andExpect { jsonPath("$.myReservationId") { value(null) } }
    }

    // 조기 종료

    @Test
    fun `일찍 끝낸 방은 예약과 면접방의 목록·상세에서 FINISHED이고 출석과 endsAt은 그대로다`() {
        val startsAt = Instant.now().minus(Duration.ofMinutes(30)).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val room = insertRoom(startsAt)
        val id =
            jdbc.queryForObject(
                "INSERT INTO reservation (room_id, member_id, role, status, attended_at, created_at, updated_at) " +
                    "VALUES (?, ?, 'INTERVIEWEE', 'ATTENDED', now(), now(), now()) RETURNING id",
                Long::class.java,
                room,
                readyId,
            )!!
        val endsAt = startsAt.plus(Duration.ofMinutes(50)).toString()

        fun assertRoomStatus(expected: String) {
            mockMvc.get(RESERVATIONS) { bearer(ready) }.andExpect {
                jsonPath("$.items[0].room.status") { value(expected) }
                jsonPath("$.items[0].room.endsAt") { value(endsAt) }
            }
            mockMvc.get("$RESERVATIONS/$id") { bearer(ready) }.andExpect {
                jsonPath("$.status") { value("ATTENDED") }
                jsonPath("$.room.status") { value(expected) }
            }
            mockMvc
                .get("/api/v1/interview-rooms") {
                    bearer(ready)
                    param("role", "INTERVIEWEE")
                    param("date", startsAt.atZone(KOREA).toLocalDate().toString())
                }.andExpect { jsonPath("$.items[0].status") { value(expected) } }
            mockMvc.get("/api/v1/interview-rooms/$room") { bearer(ready) }.andExpect {
                jsonPath("$.status") { value(expected) }
                jsonPath("$.endsAt") { value(endsAt) }
            }
        }

        assertRoomStatus("IN_PROGRESS")
        jdbc.update("UPDATE interview_room SET finished_at = now() WHERE id = ?", room)
        assertRoomStatus("FINISHED")
    }

    @Test
    fun `내 정보에 면접자 참여 횟수와 면접관 참여 횟수가 있고 활동 레벨은 없다`() {
        mockMvc
            .get("/api/v1/members/me") { bearer(ready) }
            .andExpect {
                jsonPath("$.intervieweeCount") { value(0) }
                jsonPath("$.interviewerCount") { value(0) }
                jsonPath("$.activityLevel") { doesNotExist() }
                jsonPath("$.interviewCount") { doesNotExist() }
            }
    }

    @Test
    fun `내 정보에 ticketBalance가 있다`() {
        mockMvc.get("/api/v1/members/me") { bearer(ready) }.andExpect { jsonPath("$.ticketBalance") { value(2) } }
    }

    // 탈퇴

    @Test
    fun `탈퇴한 회원의 예약은 남은 자리에 세지 않는다`() {
        val room = insertRoom(interviewee = 1)
        val withdrawing = signup("leaver@example.com")
        onboard(withdrawing, nickname = "떠남")
        addExperience(withdrawing)
        reserve(withdrawing, room, "INTERVIEWEE")
        mockMvc.delete("/api/v1/members/me") { bearer(withdrawing) }.andExpect { status { isNoContent() } }

        create(ready, room, "INTERVIEWEE").andExpect { status { isCreated() } }
    }

    // ---- 도우미 ----

    private fun signup(email: String): String = tokenOf(mockMvc.post("/api/v1/auth/signup") { json(mockMvc.signupBody(email)) })

    private fun login(email: String): String = tokenOf(mockMvc.post("/api/v1/auth/login") { json(credentials(email)) })

    private fun credentials(email: String) = loginBody(email)

    private fun tokenOf(result: ResultActionsDsl): String =
        Regex("\"accessToken\":\"([^\"]+)\"").find(result.andReturn().response.contentAsString)!!.groupValues[1]

    private fun onboard(
        token: String,
        nickname: String = "노을",
    ) {
        mockMvc
            .post("/api/v1/members/me/onboarding") {
                bearer(token)
                json("""{"nickname":"$nickname","avatarId":1,"careerLevel":"UNDER_1Y"}""")
            }.andExpect { status { isOk() } }
    }

    private fun addExperience(token: String) {
        mockMvc
            .post("/api/v1/members/me/experiences") {
                bearer(token)
                json("""{"title":"프로젝트","startMonth":"2024-03","endMonth":null,"role":"개발","description":"설명"}""")
            }.andExpect { status { isCreated() } }
    }

    private fun memberId(email: String): Long = jdbc.queryForObject("SELECT id FROM member WHERE email = ?", Long::class.java, email)!!

    private fun create(
        token: String,
        roomId: Long,
        role: String,
    ): ResultActionsDsl =
        mockMvc.post(RESERVATIONS) {
            bearer(token)
            json("""{"roomId":$roomId,"role":"$role"}""")
        }

    /** API로 예약하고 예약 ID를 돌려준다. 성공해야 한다 */
    private fun reserve(
        token: String,
        roomId: Long,
        role: String,
    ): Long {
        val response =
            create(token, roomId, role)
                .andExpect { status { isCreated() } }
                .andReturn()
                .response.contentAsString
        return idOf(response)
    }

    private fun idOf(json: String): Long = Regex("^\\{\"id\":(\\d+)").find(json)!!.groupValues[1].toLong()

    private fun idsOf(result: ResultActionsDsl): List<Long> {
        val body =
            result
                .andExpect { status { isOk() } }
                .andReturn()
                .response.contentAsString
        return Regex("\\{\"id\":(\\d+),\"status\"").findAll(body).map { it.groupValues[1].toLong() }.toList()
    }

    private fun balance(token: String): Int {
        val body =
            mockMvc
                .get("/api/v1/members/me") { bearer(token) }
                .andReturn()
                .response.contentAsString
        return Regex("\"ticketBalance\":(-?\\d+)").find(body)!!.groupValues[1].toInt()
    }

    private fun reservationCount(): Int = jdbc.queryForObject("SELECT count(*) FROM reservation", Int::class.java)!!

    private fun statusOf(id: Long): String = jdbc.queryForObject("SELECT status FROM reservation WHERE id = $id", String::class.java)!!

    /** 운영자 API로 방을 취소한다 */
    private fun cancelRoomAsAdmin(roomId: Long) {
        if (jdbc.queryForObject("SELECT count(*) FROM member WHERE email = 'admin@example.com'", Int::class.java) == 0) {
            signup("admin@example.com")
            jdbc.update("UPDATE member SET role = 'ADMIN' WHERE email = 'admin@example.com'")
        }
        val admin = login("admin@example.com")
        mockMvc
            .post("/api/v1/admin/interview-rooms/$roomId/cancel") {
                bearer(admin)
                json("""{"reason":"점검"}""")
            }.andExpect { status { isNoContent() } }
    }

    /** 방에 [role] 예약을 [count]건 직접 넣는다. 새 회원을 만들어서 붙인다 */
    private fun fill(
        roomId: Long,
        role: String,
        count: Int,
        status: String = "RESERVED",
        memberStatus: String = "ACTIVE",
    ) {
        repeat(count) {
            val n = jdbc.queryForObject("SELECT count(*) FROM member", Int::class.java)!!
            val memberId =
                jdbc.queryForObject(
                    "INSERT INTO member (email, password_hash, role, status, created_at, updated_at) " +
                        "VALUES ('filler$n@example.com', '{bcrypt}h', 'MEMBER', '$memberStatus', now(), now()) RETURNING id",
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
    }

    private fun insertRoom(
        startsAt: Instant = daysLater(3),
        interviewee: Int = 2,
        interviewer: Int = 2,
        opensAt: Instant = Instant.now().minus(Duration.ofDays(2)),
        canceled: Boolean = false,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, " +
                "canceled_at, cancel_reason, created_at, updated_at) " +
                "VALUES ('인성면접 A룸', 'PERSONALITY', ?, ?, ?, ?, ?, ?, now(), now()) RETURNING id",
            Long::class.java,
            Timestamp.from(startsAt),
            Timestamp.from(opensAt),
            interviewee,
            interviewer,
            if (canceled) Timestamp.from(Instant.now()) else null,
            if (canceled) "OPERATOR" else null,
        )!!

    private fun MockHttpServletRequestDsl.bearer(token: String) {
        header(HttpHeaders.AUTHORIZATION, "Bearer $token")
    }

    private fun MockHttpServletRequestDsl.json(body: String) {
        contentType = MediaType.APPLICATION_JSON
        content = body
    }

    companion object {
        private const val RESERVATIONS = "/api/v1/reservations"
        private val KOREA = java.time.ZoneId.of("Asia/Seoul")

        private fun daysLater(days: Long): Instant =
            Instant.now().plus(Duration.ofDays(days)).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
    }
}
