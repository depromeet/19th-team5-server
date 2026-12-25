package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.repository.MemberRepository
import com.depromeet.core.reservation.domain.Reservation
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.RoomStatus
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import com.depromeet.core.reservation.service.ReservationService
import com.depromeet.core.resume.service.CoverLetterService
import com.depromeet.core.resume.service.ExperienceService
import com.depromeet.core.resume.service.PortfolioService
import org.hibernate.resource.jdbc.spi.StatementInspector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.File
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ReservationSqlCounter : StatementInspector {
    companion object {
        val count = ThreadLocal.withInitial { 0 }
    }

    override fun inspect(sql: String): String {
        count.set(count.get() + 1)
        return sql
    }
}

// 결과와 해석은 docs/experiments/2026-12-16-reservation-validation-performance.md
// RESERVATION_EXPERIMENT=true ./gradlew test --tests '*ReservationPerformanceTest' --rerun
@EnabledIfEnvironmentVariable(named = "RESERVATION_EXPERIMENT", matches = "true")
@Import(TestcontainersConfiguration::class)
@SpringBootTest(
    properties = [
        "spring.datasource.hikari.maximum-pool-size=10",
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.depromeet.core.reservation.ReservationSqlCounter",
    ],
)
class ReservationPerformanceTest
    @Autowired
    constructor(
        private val jdbc: JdbcTemplate,
        private val members: MemberRepository,
        private val rooms: InterviewRoomRepository,
        private val reservations: ReservationRepository,
        private val experience: ExperienceService,
        private val cover: CoverLetterService,
        private val portfolio: PortfolioService,
        private val service: ReservationService,
        manager: PlatformTransactionManager,
    ) {
        private val tx = TransactionTemplate(manager)
        private val role = ReservationRole.INTERVIEWEE

        private enum class Mode { CURRENT, FULL_FIRST, PREFETCH }

        private data class Case(
            val name: String,
            val size: Int,
            val rooms: Int,
            val overlap: Int = 0,
            val full: Int = 0,
            val missing: Boolean = false,
        )

        private class Sample {
            var result = "OK"
            var sql = 0
            var elapsed = 0L
            var begin = 0L
            var member = 0L
            var room = 0L
            var hold = 0L
            var overlap = 0L
            var full = 0L
            var docs = 0L
            var balance = 0L
        }

        // 동일한 활성 회원과 공개된 방만 사용한다. 잠금 쿼리에는 JDBC 왕복과 엔티티 생성도 포함된다.
        private fun measure(
            memberId: Long,
            roomId: Long,
            mode: Mode,
            beforeRoom: () -> Unit = {},
        ): Sample {
            val s = Sample()
            ReservationSqlCounter.count.set(0)
            val start = System.nanoTime()
            var acquired = 0L
            try {
                tx.executeWithoutResult {
                    val entered = System.nanoTime()
                    s.begin = entered - start
                    checkNotNull(members.findByIdForReservation(memberId))
                    s.member = System.nanoTime() - entered

                    fun hasDocs(): Boolean {
                        val t = System.nanoTime()
                        val found = experience.hasAny(memberId) || cover.hasAny(memberId) || portfolio.hasAny(memberId)
                        s.docs = System.nanoTime() - t
                        return found
                    }

                    fun hasTicket(): Boolean {
                        val t = System.nanoTime()
                        val found = reservations.ticketBalance(memberId) >= 1
                        s.balance = System.nanoTime() - t
                        return found
                    }

                    val docs = if (mode == Mode.PREFETCH) hasDocs() else null
                    val ticket = if (docs == true) hasTicket() else null
                    beforeRoom()
                    val t = System.nanoTime()
                    val room = checkNotNull(rooms.findByIdForUpdate(roomId))
                    acquired = System.nanoTime()
                    s.room = acquired - t
                    val now = Instant.now()
                    check(room.isOpenedAt(now) && room.status(now) == RoomStatus.OPEN)

                    fun checkTime() {
                        val from = System.nanoTime()
                        val length = RoomStatus.INTERVIEW_LENGTH
                        val clash = reservations.existsOverlapping(memberId, room.startsAt!! - length, room.startsAt!! + length)
                        s.overlap = System.nanoTime() - from
                        if (clash) throw BusinessException(ErrorCode.ALREADY_RESERVED)
                    }

                    fun checkSeats() {
                        val from = System.nanoTime()
                        val full = reservations.countTaken(roomId, role.name) >= room.seatsOf(role)
                        s.full = System.nanoTime() - from
                        if (full) throw BusinessException(ErrorCode.ROOM_FULL)
                    }

                    if (mode == Mode.FULL_FIRST) checkSeats()
                    checkTime()
                    if (mode != Mode.FULL_FIRST) checkSeats()
                    if (!(docs ?: hasDocs())) throw BusinessException(ErrorCode.PROFILE_INCOMPLETE)
                    if (!(ticket ?: hasTicket())) throw BusinessException(ErrorCode.NOT_ENOUGH_TICKETS)
                    val saved = reservations.save(Reservation(roomId, memberId, role, now))
                    reservations.addTicketTransaction(memberId, "RESERVE", -1, saved.id, now)
                }
            } catch (e: BusinessException) {
                s.result = e.errorCode.name
            }
            val end = System.nanoTime()
            s.elapsed = end - start
            s.hold = end - acquired
            s.sql = ReservationSqlCounter.count.get()
            check(acquired > 0 && s.sql > 0)
            return s
        }

        // 매번 새 Testcontainers 데이터로 초기화한다. n+1~2n번 방은 시간 충돌용, 나머지 두 방은 잔액 소진용.
        private fun seed(c: Case) {
            val n = c.size
            jdbc.execute("TRUNCATE member, interview_room RESTART IDENTITY CASCADE")
            jdbc.execute(
                """
            INSERT INTO member(email,password_hash,role,status,nickname,avatar_id,career_level,created_at,updated_at)
            SELECT 'm'||i||'@example.com','{bcrypt}h','MEMBER','ACTIVE','회원'||i,1,'UNDER_1Y',now(),now()
            FROM generate_series(1,${3 * n + 2}) i
            """,
            )
            if (!c.missing) {
                jdbc.execute(
                    """
                INSERT INTO experience(member_id,title,role,description,start_month,created_at,updated_at)
                SELECT i,'t','r','d','2024-03-01',now(),now() FROM generate_series(1,$n) i
                """,
                )
            }
            jdbc.execute(
                """
            INSERT INTO interview_room(title,room_type,starts_at,opens_at,interviewee_seats,interviewer_seats,created_at,updated_at)
            SELECT '방','PERSONALITY',now()+interval '3 days'+
                CASE WHEN i > ${2 * n} THEN i * interval '1 hour' ELSE interval '0' END,
                now()-interval '1 day',2,2,now(),now() FROM generate_series(1,${2 * n + 2}) i
            """,
            )
            val insert = "INSERT INTO reservation(room_id,member_id,role,status,created_at,updated_at)"
            jdbc.execute("$insert SELECT i+$n,i,'INTERVIEWEE','RESERVED',now(),now() FROM generate_series(1,${c.overlap}) i")
            jdbc.execute(
                """
            $insert SELECT i,$n+2*i-j,'INTERVIEWEE','RESERVED',now(),now()
            FROM generate_series(${c.overlap + 1},${c.overlap + c.full}) i CROSS JOIN generate_series(0,1) j
            """,
            )
            if (c.rooms < n && !c.missing) {
                jdbc.execute("$insert SELECT i,$n+i,'INTERVIEWEE','RESERVED',now(),now() FROM generate_series(1,${c.rooms}) i")
            }
            jdbc.execute("INSERT INTO ticket_transaction(member_id,type,amount,created_at) SELECT id,'SIGNUP',2,now() FROM member")
            reserveTickets()
        }

        /** 아직 내역이 없는 예약에 넣는다. 이 실험의 예약은 모두 면접자다 */
        private fun reserveTickets() =
            jdbc.execute(
                "INSERT INTO ticket_transaction(member_id,type,amount,reservation_id,created_at) " +
                    "SELECT member_id,'RESERVE',-1,id,now() FROM reservation ON CONFLICT DO NOTHING",
            )

        private fun stored() = jdbc.queryForList("SELECT room_id,member_id,status FROM reservation ORDER BY room_id,member_id")

        @Test
        fun compareWithService() {
            for (kind in listOf("ok", "full", "overlap", "both", "missing", "empty")) {
                fun setup() {
                    seed(Case(kind, 1, 1, missing = kind == "missing"))
                    val rows =
                        when (kind) {
                            "full" -> listOf(1 to 2, 1 to 3)
                            "overlap" -> listOf(2 to 1)
                            "both" -> listOf(1 to 2, 1 to 3, 2 to 1)
                            "empty" -> listOf(3 to 1, 4 to 1)
                            else -> emptyList()
                        }
                    for ((room, member) in rows) {
                        jdbc.update(
                            "INSERT INTO reservation(room_id,member_id,role,status,created_at,updated_at) VALUES (?,?,'INTERVIEWEE','RESERVED',now(),now())",
                            room,
                            member,
                        )
                    }
                    reserveTickets()
                }
                setup()
                val expected =
                    try {
                        service.create(1, 1, role)
                        "OK"
                    } catch (e: BusinessException) {
                        e.errorCode.name
                    }
                val state = stored()
                if (kind == "both") check(expected == "ALREADY_RESERVED")
                for (mode in Mode.entries) {
                    setup()
                    val actual = measure(1, 1, mode).result
                    val changed = kind == "both" && mode == Mode.FULL_FIRST
                    check(actual == if (changed) "ROOM_FULL" else expected)
                    check(stored() == state)
                    println("$kind $mode production=$expected observed=$actual")
                }
            }
        }

        @Test
        fun refundBetweenReads() {
            for (mode in Mode.entries) {
                seed(Case("refund", 1, 1))
                jdbc.execute(
                    "INSERT INTO reservation(room_id,member_id,role,status,created_at,updated_at) SELECT i,1,'INTERVIEWEE','RESERVED',now(),now() FROM generate_series(3,4) i",
                )
                reserveTickets()
                val id = jdbc.queryForObject("SELECT id FROM reservation WHERE room_id=3", Long::class.java)!!
                val s =
                    measure(1, 1, mode) {
                        // 별도 트랜잭션에서 실제 취소를 커밋한 뒤 방 잠금 쿼리를 진행한다.
                        java.util.concurrent.CompletableFuture
                            .runAsync { service.cancel(1, id) }
                            .get(10, TimeUnit.SECONDS)
                    }
                check(s.result == if (mode == Mode.PREFETCH) "NOT_ENOUGH_TICKETS" else "OK")
                check(reservations.ticketBalance(1) == if (mode == Mode.PREFETCH) 1L else 0L)
                println("refund $mode observed=${s.result}")
            }
        }

        @Test
        fun benchmark() {
            val cases =
                listOf(
                    Case("mixed", 100, 100, 10, 10),
                    Case("full90", 100, 100, 5, 90),
                    Case("overlap90", 100, 100, 90, 5),
                    Case("success", 100, 100),
                    Case("ten", 10, 10),
                    Case("fiveRooms", 50, 5),
                    Case("last100", 100, 1),
                    Case("last500", 500, 1),
                    Case("missing", 100, 1, missing = true),
                )
            // 실행마다 덮어쓰지 않도록 RESERVATION_EXPERIMENT_OUT으로 출력 폴더를 바꿀 수 있다. 환경은 env.txt로 같이 남긴다.
            val outDir = File(System.getenv("RESERVATION_EXPERIMENT_OUT") ?: "build/reservation-experiment")
            outDir.mkdirs()
            val runtime = Runtime.getRuntime()
            File(outDir, "env.txt").writeText(
                listOf(
                    "availableProcessors=${runtime.availableProcessors()}",
                    "maxHeapMb=${runtime.maxMemory() / 1024 / 1024}",
                    "jvm=${System.getProperty("java.vm.name")} ${System.getProperty("java.version")}",
                    "os=${System.getProperty("os.name")} ${System.getProperty("os.arch")}",
                    "appCpus=${System.getenv("EXPERIMENT_APP_CPUS") ?: "unset"}",
                    "appMemory=${System.getenv("EXPERIMENT_APP_MEMORY") ?: "unset"}",
                    "dbCpus=${System.getenv("EXPERIMENT_DB_CPUS") ?: "unset"}",
                    "dbMemoryMb=${System.getenv("EXPERIMENT_DB_MEMORY_MB") ?: "unset"}",
                    "gitCommit=${System.getenv("EXPERIMENT_GIT_COMMIT") ?: "unset"}",
                    "startedAt=${java.time.Instant.now()}",
                ).joinToString("\n", postfix = "\n"),
            )
            val file = File(outDir, "samples.csv")
            file.bufferedWriter().use { out ->
                out.appendLine("scenario,round,mode,batchNs,result,sql,elapsed,begin,member,room,hold,overlap,full,docs,balance")
                Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                    for (round in 0..5) {
                        for ((index, c) in cases.withIndex()) {
                            for (offset in Mode.entries.indices) {
                                val mode = Mode.entries[(round + offset + index) % Mode.entries.size]
                                seed(c)
                                val ready = CountDownLatch(c.size)
                                val gate = CountDownLatch(1)
                                val jobs =
                                    List(c.size) { i ->
                                        executor.submit<Sample> {
                                            ready.countDown()
                                            check(gate.await(30, TimeUnit.SECONDS))
                                            measure(i + 1L, i % c.rooms + 1L, mode)
                                        }
                                    }
                                check(ready.await(30, TimeUnit.SECONDS))
                                val start = System.nanoTime()
                                gate.countDown()
                                val results = jobs.map { it.get(60, TimeUnit.SECONDS) }
                                val batch = System.nanoTime() - start
                                val success = if (c.missing) 0 else c.rooms - c.overlap - c.full
                                check(results.count { it.result == "OK" } == success)
                                check(results.count { it.result == "ALREADY_RESERVED" } == c.overlap)
                                check(results.count { it.result == "ROOM_FULL" } == if (c.missing) 0 else c.size - c.rooms + c.full)
                                check(results.count { it.result == "PROFILE_INCOMPLETE" } == if (c.missing) c.size else 0)
                                val counts = jdbc.queryForList("SELECT count(*) FROM reservation GROUP BY room_id", Long::class.java)
                                check(counts.all { checkNotNull(it) <= 2 })
                                check(
                                    jdbc.queryForObject(
                                        "SELECT count(*) FROM reservation WHERE member_id <= ? AND room_id <= ?",
                                        Int::class.java,
                                        c.size,
                                        c.rooms,
                                    ) ==
                                        success,
                                )
                                for (s in results) {
                                    out.appendLine(
                                        "${c.name},$round,$mode,$batch,${s.result},${s.sql},${s.elapsed},${s.begin},${s.member},${s.room},${s.hold},${s.overlap},${s.full},${s.docs},${s.balance}",
                                    )
                                }
                                out.flush()
                            }
                        }
                    }
                }
            }
        }
    }
