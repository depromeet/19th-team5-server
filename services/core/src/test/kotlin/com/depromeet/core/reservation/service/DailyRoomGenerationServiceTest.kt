package com.depromeet.core.reservation.service

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.reservation.domain.InterviewRoomPolicy
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executors

/** 설계: docs/design/reservation.md 「하루 방 자동 생성」. 정책 RSV-04. 시각은 고정 값이다 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class DailyRoomGenerationServiceTest {
    @Autowired
    lateinit var service: DailyRoomGenerationService

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private val zone = ZoneId.of("Asia/Seoul")

    private fun kst(
        day: Int,
        hour: Int,
        minute: Int = 0,
    ): Instant =
        LocalDate
            .of(2030, 1, day)
            .atTime(hour, minute)
            .atZone(zone)
            .toInstant()

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE reservation, interview_room, room_generation_day, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE",
        )
    }

    private fun startsOf(day: Int): List<String> =
        jdbc
            .queryForList(
                "SELECT to_char(starts_at AT TIME ZONE 'Asia/Seoul', 'DD HH24:MI') FROM interview_room " +
                    "WHERE starts_at >= ? AND starts_at < ? ORDER BY starts_at",
                String::class.java,
                Timestamp.from(kst(day, 0)),
                Timestamp.from(kst(day + 1, 0)),
            ).map { it ?: "" }

    @Test
    fun `오늘과 내일 방 9개씩 18개를 만든다`() {
        val created = service.ensureRooms(kst(10, 0, 5))

        assertThat(created).isEqualTo(18)
        val slots = listOf("09:00", "10:00", "11:00", "14:00", "15:00", "16:00", "19:00", "20:00", "21:00")
        assertThat(startsOf(10)).containsExactlyElementsOf(slots.map { "10 $it" })
        assertThat(startsOf(11)).containsExactlyElementsOf(slots.map { "11 $it" })
        assertThat(startsOf(12)).isEmpty()
    }

    @Test
    fun `방은 정원 2대2 인성 면접이고 그날 00시에 공개한다`() {
        service.ensureRooms(kst(10, 0, 5))

        val row = jdbc.queryForMap("SELECT * FROM interview_room WHERE starts_at = ?", Timestamp.from(kst(11, 20)))
        assertThat(row["title"]).isEqualTo("인성 면접 20:00")
        assertThat(row["room_type"]).isEqualTo("PERSONALITY")
        assertThat((row["interviewee_seats"] as Number).toInt()).isEqualTo(2)
        assertThat((row["interviewer_seats"] as Number).toInt()).isEqualTo(2)
        assertThat((row["opens_at"] as java.sql.Timestamp).toInstant()).isEqualTo(kst(11, 0))
        assertThat((row["canceled_at"])).isNull()
    }

    @Test
    fun `같은 날을 다시 돌려도 새로 만들지 않는다`() {
        service.ensureRooms(kst(10, 0, 5))

        assertThat(service.ensureRooms(kst(10, 12))).isZero()
        assertThat(service.ensureRooms(kst(10, 23, 59))).isZero()
        assertThat(jdbc.queryForObject("SELECT count(*) FROM interview_room", Int::class.java)).isEqualTo(18)
    }

    @Test
    fun `다음 날이 되면 그다음 날 방을 더 만든다`() {
        service.ensureRooms(kst(10, 0, 5))

        assertThat(service.ensureRooms(kst(11, 0, 5))).isEqualTo(9)
        assertThat(startsOf(12)).hasSize(9)
    }

    @Test
    fun `이미 지난 슬롯은 만들지 않는다`() {
        // 15:30에 처음 켠 경우 오늘은 16·19·20·21시만 남는다
        val created = service.ensureRooms(kst(10, 15, 30))

        assertThat(created).isEqualTo(4 + 9)
        assertThat(startsOf(10)).containsExactly("10 16:00", "10 19:00", "10 20:00", "10 21:00")
    }

    @Test
    fun `시작 정각인 슬롯은 만들지 않는다`() {
        service.ensureRooms(kst(10, 9, 0))

        assertThat(startsOf(10).first()).isEqualTo("10 10:00")
    }

    @Test
    fun `운영자가 취소한 슬롯은 같은 날 다시 만들지 않는다`() {
        service.ensureRooms(kst(10, 0, 5))
        jdbc.update(
            "UPDATE interview_room SET canceled_at = now(), cancel_reason = 'OPERATOR' WHERE starts_at = ?",
            Timestamp.from(kst(10, 20)),
        )

        service.ensureRooms(kst(10, 12))

        assertThat(startsOf(10).count { it == "10 20:00" }).isOne()
    }

    @Test
    fun `운영자가 먼저 등록한 방이 있어도 만들고 서로 겹쳐도 막지 않는다`() {
        jdbc.update(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES ('직접 등록', 'PERSONALITY', ?, ?, 1, 1, now(), now())",
            Timestamp.from(kst(10, 20)),
            Timestamp.from(kst(10, 0)),
        )

        service.ensureRooms(kst(10, 0, 5))

        assertThat(startsOf(10).count { it == "10 20:00" }).isEqualTo(2)
    }

    @Test
    fun `여러 서버가 동시에 돌려도 한 번만 만든다`() {
        val pool = Executors.newFixedThreadPool(8)
        try {
            val created = (1..8).map { pool.submit<Int> { service.ensureRooms(kst(10, 0, 5)) } }.map { it.get() }

            assertThat(created.sum()).isEqualTo(18)
            assertThat(jdbc.queryForObject("SELECT count(*) FROM interview_room", Int::class.java)).isEqualTo(18)
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun `만든 방은 슬롯 규칙을 따른다`() {
        service.ensureRooms(kst(10, 0, 5))

        val all = jdbc.queryForList("SELECT starts_at FROM interview_room", Timestamp::class.java)
        assertThat(all).allMatch { InterviewRoomPolicy.isFixedSlot(it!!.toInstant()) }
    }
}
