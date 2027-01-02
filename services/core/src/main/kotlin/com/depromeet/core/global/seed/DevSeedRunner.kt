@file:Suppress("ktlint:standard:max-line-length")

package com.depromeet.core.global.seed

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 로컬 개발용 시험 데이터 (docs/design/dev-seed.md). 프론트가 가입 없이 조회 화면을 확인하려고 만든다.
 *
 * - `local`과 `dev` 프로필에서만 뜬다. 끄려면 `dev.seed.enabled=false`.
 *   비밀번호는 `dev.seed.password` 설정값이다. local에서는 application.yml의 local 블록이, dev에서는 환경 변수 `DEV_SEED_PASSWORD`가 채운다. 비어 있으면 넣지 않는다.
 * - 시작할 때마다 시험 계정(`@moing.test`)의 서류·예약·평가·요청과 제목이 `[시험]`으로 시작하는 방을 지우고 다시 만든다.
 *   시각은 지금 기준 상대값이라 며칠 뒤에 켜도 방 상태가 현재와 맞는다. 계정 행은 그대로 둔다. 다만 로컬 서명 키가 켤 때마다 새로 만들어지므로 재시작하면 이전 액세스 토큰은 무효다(다시 로그인).
 * - 엔티티를 거치지 않고 SQL로 넣는다. 정책(예약 마감, 면접권 등)을 건너뛰고 원하는 상태를 바로 만들기 위해서다.
 */
@Component
@Profile("local", "dev")
@ConditionalOnProperty(name = ["dev.seed.enabled"], havingValue = "true", matchIfMissing = true)
class DevSeedRunner(
    private val jdbc: JdbcTemplate,
    private val passwordEncoder: PasswordEncoder,
    private val clock: Clock,
    private val transactionTemplate: TransactionTemplate,
    @Value("\${dev.seed.password:}") private val password: String,
) : ApplicationRunner {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun run(args: ApplicationArguments) {
        if (password.isBlank()) {
            log.warn("dev.seed.password가 비어 있어 시험 데이터를 넣지 않습니다.")
            return
        }
        transactionTemplate.executeWithoutResult { seed() }
        log.info("시험 데이터를 넣었습니다. 계정은 {} 형식이고 비밀번호는 docs/design/dev-seed.md에 있습니다.", "*@$EMAIL_DOMAIN")
    }

    fun seed() {
        val now = clock.instant()
        clear()

        val admin1 = member("admin1@$EMAIL_DOMAIN", "ADMIN", "운영1(T)", 1, "OVER_3Y", now)
        val admin2 = member("admin2@$EMAIL_DOMAIN", "ADMIN", "운영2(T)", 2, "OVER_3Y", now)
        // 닉네임은 6글자까지라 이름 뒤에 (T)를 붙여 시험 계정임을 드러낸다
        val user1 = member("user1@$EMAIL_DOMAIN", "MEMBER", "김재현(T)", 1, "UNDER_1Y", now)
        val user2 = member("user2@$EMAIL_DOMAIN", "MEMBER", "정혜연(T)", 2, "Y1_TO_3", now)
        val user3 = member("user3@$EMAIL_DOMAIN", "MEMBER", "김호중(T)", 1, "OVER_3Y", now)
        check(setOf(admin1, admin2, user1, user2, user3).size == 5)

        documents(user1, user2, user3, now)
        rooms(user1, user2, user3, now)
        tickets(now)
    }

    /** 시험 데이터만 지운다. 평가·질문·좋아요·서비스 평가·알림·면접권 내역·예약·요청·감사 로그·서류를 참조 순서대로 지우고, 방은 제목으로 찾는다 */
    private fun clear() {
        val seedMembers = "SELECT id FROM member WHERE email LIKE '%@$EMAIL_DOMAIN'"
        val seedRooms = "SELECT id FROM interview_room WHERE title LIKE '$ROOM_PREFIX%'"
        val seedReservations = "SELECT id FROM reservation WHERE member_id IN ($seedMembers) OR room_id IN ($seedRooms)"
        jdbc.update(
            "DELETE FROM evaluation WHERE interviewer_reservation_id IN ($seedReservations) OR interviewee_reservation_id IN ($seedReservations)",
        )
        jdbc.update(
            "DELETE FROM interview_question WHERE interviewer_reservation_id IN ($seedReservations) " +
                "OR interviewee_reservation_id IN ($seedReservations)",
        )
        jdbc.update(
            "DELETE FROM answer_recording WHERE asked_question_id IN (SELECT id FROM asked_question " +
                "WHERE interviewer_reservation_id IN ($seedReservations) OR interviewee_reservation_id IN ($seedReservations))",
        )
        jdbc.update(
            "DELETE FROM asked_question WHERE interviewer_reservation_id IN ($seedReservations) " +
                "OR interviewee_reservation_id IN ($seedReservations)",
        )
        jdbc.update(
            "DELETE FROM interviewer_like WHERE interviewer_reservation_id IN ($seedReservations) " +
                "OR interviewee_reservation_id IN ($seedReservations)",
        )
        jdbc.update("DELETE FROM service_review WHERE member_id IN ($seedMembers)")
        jdbc.update("DELETE FROM room_request WHERE member_id IN ($seedMembers) OR room_id IN ($seedRooms)")
        jdbc.update("DELETE FROM notification WHERE reservation_id IN ($seedReservations) OR room_id IN ($seedRooms)")
        jdbc.update("DELETE FROM ticket_transaction WHERE member_id IN ($seedMembers) OR reservation_id IN ($seedReservations)")
        jdbc.update("DELETE FROM reservation WHERE id IN ($seedReservations)")
        jdbc.update("DELETE FROM audit_log WHERE room_id IN ($seedRooms)")
        jdbc.update("DELETE FROM interview_room WHERE id IN ($seedRooms)")
        jdbc.update("DELETE FROM experience WHERE member_id IN ($seedMembers)")
        jdbc.update("DELETE FROM cover_letter WHERE member_id IN ($seedMembers)")
    }

    /** 가입 2장과, 위에서 넣은 예약의 차감·환불·보상 내역 */
    private fun tickets(now: Instant) {
        val seedMembers = "SELECT id FROM member WHERE email LIKE '%@$EMAIL_DOMAIN'"
        jdbc.update(
            "INSERT INTO ticket_transaction (member_id, type, amount, created_at) SELECT id, 'SIGNUP', 2, ? FROM ($seedMembers) m",
            ts(now),
        )
        jdbc.update(
            "INSERT INTO ticket_transaction (member_id, type, amount, reservation_id, created_at) " +
                "SELECT v.member_id, t.type, t.amount, v.id, ? FROM reservation v " +
                "JOIN (VALUES (1, 'RESERVE', -1), (2, 'REFUND', 1), (3, 'REWARD', 1)) AS t (seq, type, amount) ON CASE t.type " +
                "WHEN 'RESERVE' THEN v.role = 'INTERVIEWEE' " +
                "WHEN 'REFUND' THEN v.role = 'INTERVIEWEE' AND v.status = 'CANCELED' " +
                "ELSE v.rewarded_at IS NOT NULL END " +
                "WHERE v.member_id IN ($seedMembers) ORDER BY v.id, t.seq",
            ts(now),
        )
    }

    /** 계정이 없을 때만 만든다. 있으면 id를 그대로 돌려준다 */
    private fun member(
        email: String,
        role: String,
        nickname: String,
        avatarId: Int,
        careerLevel: String,
        now: Instant,
    ): Long {
        val existing = jdbc.queryForList("SELECT id FROM member WHERE email = ?", Long::class.java, email)
        if (existing.isNotEmpty()) {
            // 이미 있는 계정도 설정한 비밀번호로 맞춘다. 비밀번호 설정을 바꿔도 계정을 지우지 않아도 된다
            jdbc.update(
                "UPDATE member SET password_hash = ?, nickname = ?, avatar_id = ?, career_level = ?, status = 'ACTIVE', " +
                    "warning_count = 0, restricted_until = NULL, updated_at = ? WHERE id = ?",
                passwordEncoder.encode(password),
                nickname,
                avatarId,
                careerLevel,
                ts(now),
                existing.first(),
            )
            return existing.first()!!
        }
        return jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at) " +
                "VALUES (?, ?, ?, 'ACTIVE', ?, ?, ?, ?, ?) RETURNING id",
            Long::class.java,
            email,
            passwordEncoder.encode(password),
            role,
            nickname,
            avatarId,
            careerLevel,
            ts(now),
            ts(now),
        )!!
    }

    private fun documents(
        user1: Long,
        user2: Long,
        user3: Long,
        now: Instant,
    ) {
        experience(user1, "배달 앱 주문 서비스 개발", "백엔드 개발자", "주문·결제 API를 만들고 장애 대응 문서를 정리했습니다.", "2024-03-01", "2025-02-01", now)
        experience(user1, "사내 해커톤 팀 리드", "팀 리드", "5명 팀을 이끌며 2주 만에 사내 메신저 봇을 출시했습니다.", "2025-06-01", null, now)
        experience(user2, "커머스 플랫폼 운영", "서버 개발자", "트래픽이 몰리는 쿠폰 발급 API의 응답 시간을 800ms에서 120ms로 줄였습니다.", "2022-01-01", "2024-12-01", now)
        experience(user2, "스타트업 초기 멤버", "풀스택 개발자", "MVP부터 정식 출시까지 6개월간 프론트와 서버를 함께 맡았습니다.", "2025-01-01", null, now)

        experience(user3, "결제 시스템 리뉴얼", "테크 리드", "레거시 결제 모듈을 나눠 장애 시간을 월 3시간에서 20분으로 줄였습니다.", "2020-02-01", "2024-06-01", now)
        experience(user3, "개발자 스터디 운영", "운영자", "주 1회 모의 면접 스터디를 1년간 운영했습니다.", "2024-07-01", null, now)

        coverLetter(user1, "저는 문제를 작게 나눠 먼저 동작하는 것을 만든 뒤 고치는 방식으로 일합니다. 해커톤에서 이 방식으로 2주 만에 결과물을 냈습니다.", now)
        coverLetter(user3, "팀이 같은 방향을 보도록 기준을 글로 남기는 일을 좋아합니다. 면접에서도 근거를 설명하는 연습을 해 왔습니다.", now)
        coverLetter(user2, "서비스가 느려지는 순간을 숫자로 보는 일에 흥미를 느껴 백엔드를 선택했습니다. 병목을 찾아 줄여 본 경험을 이야기하고 싶습니다.", now)
    }

    private fun rooms(
        user1: Long,
        user2: Long,
        user3: Long,
        now: Instant,
    ) {
        val past1 = room("지난주 인성면접", days(-3, 19), 2, 2, now)
        val past2 = room("어제 인성면접", days(-1, 20), 2, 2, now)
        val soon = room("곧 시작하는 인성면접", now.plus(Duration.ofMinutes(40)), 2, 2, now)
        val tomorrow = room("내일 인성면접", days(1, 19), 2, 2, now)
        val twoDays = room("모레 인성면접", days(2, 20), 2, 2, now)
        val full = room("면접자 자리 마감 인성면접", days(3, 19), 1, 1, now)
        val canceled = room("취소된 인성면접", days(4, 19), 2, 2, now)
        room("공개 전 인성면접", days(6, 19), 2, 2, now, opensAt = now.plus(Duration.ofDays(1)))

        // 지난 방은 노쇼를 확정한 것으로 둔다. 안 그러면 스케줄러가 끝난 방의 시험 데이터를 바꾼다
        jdbc.update("UPDATE interview_room SET attendance_checked_at = ? WHERE id IN (?, ?)", ts(now), past1, past2)

        // 끝난 방 둘: 서로 면접자와 면접관이 되어 평가표와 면접권 지급까지 끝난 상태. 결과 봉투와 면접 횟수가 나온다
        val p1Interviewee = reservation(past1, user1, "INTERVIEWEE", "ATTENDED", null, now)
        val p1Interviewer = reservation(past1, user2, "INTERVIEWER", "ATTENDED", days(-3, 19).plus(Duration.ofMinutes(35)), now)
        evaluation(
            p1Interviewer,
            p1Interviewee,
            listOf("CONFIDENT_ATTITUDE", "SPECIFIC_EXAMPLE"),
            listOf("LACKS_EVIDENCE"),
            "경험을 구체적으로 말해서 이해가 잘 됐어요. 결론부터 말하면 더 좋겠습니다.",
            now,
        )
        question(p1Interviewer, p1Interviewee, 0, "가장 기억에 남는 협업 경험을 말씀해 주세요.", "협업 방식과 역할을 확인한다", "상황-행동-결과 순서로", now)
        question(p1Interviewer, p1Interviewee, 1, "실패한 경험에서 배운 점은 무엇인가요?", "회고 습관을 확인한다", null, now)

        // 면접관이 둘이라 결과 봉투에 한 줄 평이 두 개 나온다
        val p1Interviewer2 = reservation(past1, user3, "INTERVIEWER", "ATTENDED", days(-3, 19).plus(Duration.ofMinutes(35)), now)
        evaluation(
            p1Interviewer2,
            p1Interviewee,
            listOf("LOGICAL_ANSWER", "CLEAR_DELIVERY"),
            listOf("TOO_LONG", "LATE_CONCLUSION"),
            "차분하게 답변해서 믿음이 갔어요.",
            now,
        )

        val p2Interviewee = reservation(past2, user2, "INTERVIEWEE", "ATTENDED", null, now)
        val p2Interviewer = reservation(past2, user1, "INTERVIEWER", "ATTENDED", days(-1, 20).plus(Duration.ofMinutes(35)), now)
        evaluation(
            p2Interviewer,
            p2Interviewee,
            listOf("LOGICAL_ANSWER", "JOB_UNDERSTANDING", "CLEAR_DELIVERY"),
            listOf("TOO_FAST"),
            null,
            now,
        )

        // 곧 시작하는 방(예약 마감, 면접관이 서류를 볼 수 있는 시간): 서류 열람과 준비 질문 조회
        val soonInterviewee = reservation(soon, user1, "INTERVIEWEE", "RESERVED", null, now)
        val soonInterviewer = reservation(soon, user2, "INTERVIEWER", "RESERVED", null, now)
        question(soonInterviewer, soonInterviewee, 0, "자기소개를 1분 안에 해 주세요.", "첫인상과 말하기 구조를 본다", "직무와 강점을 먼저 말한다", now)

        reservation(twoDays, user2, "INTERVIEWER", "RESERVED", null, now)
        reservation(full, user2, "INTERVIEWEE", "RESERVED", null, now)
        reservation(canceled, user1, "INTERVIEWEE", "CANCELED", null, now, cancelReason = "ROOM_CANCELED")
        jdbc.update("UPDATE interview_room SET canceled_at = ?, cancel_reason = 'OPERATOR' WHERE id = ?", ts(now), canceled)

        // 개설 요청: 접수, 검토 중, 방 개설 완료 (운영자 목록)
        roomRequest(
            user1,
            "내일 저녁에 면접방을 열어 주세요",
            days(1, 19),
            "퇴근 후 시간대에 연습하고 싶어요.",
            "OPENED",
            tomorrow,
            now.minus(Duration.ofHours(30)),
            now,
        )
        roomRequest(user1, "주말 오전 면접방 요청", days(5, 10), "주말 오전 시간이 비어 있습니다.", "RECEIVED", null, now.minus(Duration.ofHours(5)), now)
        roomRequest(user2, "평일 점심 면접방 요청", days(7, 12), "점심시간에 30분씩 면접관을 해 보고 싶어요.", "IN_REVIEW", null, now.minus(Duration.ofHours(2)), now)
    }

    private fun room(
        title: String,
        startsAt: Instant,
        intervieweeSeats: Int,
        interviewerSeats: Int,
        now: Instant,
        opensAt: Instant = minOf(now, startsAt).minus(Duration.ofDays(1)),
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO interview_room (title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES (?, 'PERSONALITY', ?, ?, ?, ?, ?, ?) RETURNING id",
            Long::class.java,
            "$ROOM_PREFIX$title",
            ts(startsAt),
            ts(opensAt),
            intervieweeSeats,
            interviewerSeats,
            ts(now),
            ts(now),
        )!!

    private fun reservation(
        roomId: Long,
        memberId: Long,
        role: String,
        status: String,
        rewardedAt: Instant?,
        now: Instant,
        cancelReason: String? = null,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO reservation (room_id, member_id, role, status, cancel_reason, rewarded_at, attended_at, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id",
            Long::class.java,
            roomId,
            memberId,
            role,
            status,
            cancelReason,
            rewardedAt?.let(::ts),
            if (status == "ATTENDED") ts(now) else null,
            ts(now),
            ts(now),
        )!!

    private fun evaluation(
        interviewerReservation: Long,
        intervieweeReservation: Long,
        good: List<String>,
        improvement: List<String>,
        comment: String?,
        now: Instant,
    ) {
        val id =
            jdbc.queryForObject(
                "INSERT INTO evaluation (interviewer_reservation_id, interviewee_reservation_id, comment, created_at) " +
                    "VALUES (?, ?, ?, ?) RETURNING id",
                Long::class.java,
                interviewerReservation,
                intervieweeReservation,
                comment,
                ts(now),
            )!!
        (good + improvement).forEach { jdbc.update("INSERT INTO evaluation_keyword (evaluation_id, code) VALUES (?, ?)", id, it) }
    }

    private fun question(
        interviewerReservation: Long,
        intervieweeReservation: Long,
        position: Int,
        question: String,
        intent: String,
        answerGuide: String?,
        now: Instant,
    ) {
        jdbc.update(
            "INSERT INTO interview_question (interviewer_reservation_id, interviewee_reservation_id, position, question, intent, " +
                "answer_guide, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            interviewerReservation,
            intervieweeReservation,
            position,
            question,
            intent,
            answerGuide,
            ts(now),
        )
    }

    private fun roomRequest(
        memberId: Long,
        title: String,
        startsAt: Instant,
        reason: String,
        status: String,
        roomId: Long?,
        createdAt: Instant,
        now: Instant,
    ) {
        jdbc.update(
            "INSERT INTO room_request (member_id, title, starts_at, reason, status, room_id, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            memberId,
            title,
            ts(startsAt),
            reason,
            status,
            roomId,
            ts(createdAt),
            ts(now),
        )
    }

    private fun experience(
        memberId: Long,
        title: String,
        role: String,
        description: String,
        startMonth: String,
        endMonth: String?,
        now: Instant,
    ) {
        jdbc.update(
            "INSERT INTO experience (member_id, title, role, description, start_month, end_month, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            memberId,
            title,
            role,
            description,
            java.sql.Date.valueOf(LocalDate.parse(startMonth)),
            endMonth?.let { java.sql.Date.valueOf(LocalDate.parse(it)) },
            ts(now),
            ts(now),
        )
    }

    private fun coverLetter(
        memberId: Long,
        content: String,
        now: Instant,
    ) {
        jdbc.update(
            "INSERT INTO cover_letter (member_id, content, created_at, updated_at) VALUES (?, ?, ?, ?)",
            memberId,
            content,
            ts(now),
            ts(now),
        )
    }

    /** 오늘(한국 날짜)에서 [dayOffset]일 뒤 [hour]시 */
    private fun days(
        dayOffset: Int,
        hour: Int,
    ): Instant =
        LocalDate
            .now(clock.withZone(SEOUL))
            .plusDays(dayOffset.toLong())
            .atTime(hour, 0)
            .atZone(SEOUL)
            .toInstant()

    private fun ts(instant: Instant): Timestamp = Timestamp.from(instant)

    companion object {
        const val EMAIL_DOMAIN = "moing.test"
        const val ROOM_PREFIX = "[시험] "
        private val SEOUL: ZoneId = ZoneId.of("Asia/Seoul")
    }
}
