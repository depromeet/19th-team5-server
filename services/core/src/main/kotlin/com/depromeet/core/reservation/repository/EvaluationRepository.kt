package com.depromeet.core.reservation.repository

import com.depromeet.core.reservation.domain.Evaluation
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

/** 면접관이 평가해야 하는 면접자 한 명과 그 면접관이 냈는지 */
interface EvaluationTarget {
    val id: Long
    val memberId: Long
    val nickname: String?
    val avatarId: Int?
    val submitted: Boolean
}

/** 결과 봉투가 읽는 방의 면접관 한 명. [withdrawn]이면 닉네임과 아바타는 이미 지워져 있다 (ACC-13) */
interface RoomInterviewer {
    val reservationId: Long
    val nickname: String?
    val avatarId: Int?
    val status: String
    val withdrawn: Boolean
}

/** 회원이 면접자로 받은 키워드 하나와 받은 횟수 */
interface ReceivedKeywordCount {
    val memberId: Long
    val code: String
    val count: Long
}

/** [RoomInterviewer]에 방 ID를 붙인 것. 여러 방을 한 쿼리로 읽을 때 쓴다 */
interface RoomInterviewerRow : RoomInterviewer {
    val roomId: Long
}

/** 평가표 한 장의 키워드 하나. 면접 기록이 여러 예약의 평가표를 한 쿼리로 읽는다 */
interface EvaluationKeywordRow {
    val interviewerReservationId: Long
    val intervieweeReservationId: Long
    val code: String
}

interface EvaluationRepository : JpaRepository<Evaluation, Long> {
    /** 이 방의 면접관 예약 전부를 예약 ID 순으로. 결과 봉투의 면접관 번호와 공개 조건이 이 순서와 목록을 쓴다 */
    @Query(
        value =
            """
            SELECT r.id AS reservationId, m.nickname AS nickname, m.avatar_id AS avatarId, r.status AS status,
                   (m.status = 'WITHDRAWN') AS withdrawn
            FROM reservation r JOIN member m ON m.id = r.member_id
            WHERE r.room_id = :roomId AND r.role = 'INTERVIEWER'
            ORDER BY r.id
            """,
        nativeQuery = true,
    )
    fun findRoomInterviewers(roomId: Long): List<RoomInterviewer>

    fun existsByInterviewerReservationIdAndIntervieweeReservationId(
        interviewerReservationId: Long,
        intervieweeReservationId: Long,
    ): Boolean

    /** 이 면접자 예약이 받은 평가표를 낸 면접관 예약 ID 순으로. 키워드는 지연 로딩이라 트랜잭션 안에서 읽는다 */
    fun findAllByIntervieweeReservationIdOrderByInterviewerReservationId(intervieweeReservationId: Long): List<Evaluation>

    /**
     * 이 방에서 면접관이 맡은 면접자: 취소·노쇼(중도 이탈 포함)가 아니고 탈퇴하지 않은 면접자 예약 전부 (예약 ID 순).
     * `submitted`는 [interviewerReservationId] 면접관이 이미 평가표를 냈는지. 탈퇴한 면접자는 빠진다 (ACC-13).
     */
    @Query(
        value =
            """
            SELECT t.id AS id, t.member_id AS memberId, m.nickname AS nickname, m.avatar_id AS avatarId,
                   EXISTS (
                       SELECT 1 FROM evaluation e
                       WHERE e.interviewer_reservation_id = :interviewerReservationId AND e.interviewee_reservation_id = t.id
                   ) AS submitted
            FROM reservation t JOIN member m ON m.id = t.member_id
            WHERE t.room_id = :roomId AND t.role = 'INTERVIEWEE' AND t.status NOT IN ('CANCELED', 'NO_SHOW')
              AND m.status <> 'WITHDRAWN'
            ORDER BY t.id
            """,
        nativeQuery = true,
    )
    fun findTargets(
        roomId: Long,
        interviewerReservationId: Long,
    ): List<EvaluationTarget>

    /**
     * 회원들이 면접자 예약으로 받은 키워드를 키워드별로 센다. 한 쿼리로 읽는다.
     * 자유방, 취소된 예약의 평가표와 `NONE`(아쉬운 점 없음)은 세지 않는다. 낸 면접관이 탈퇴했어도 평가표는 남으므로 센다 (ACC-13).
     */
    @Query(
        value =
            """
            SELECT r.member_id AS memberId, k.code AS code, COUNT(*) AS count
            FROM evaluation_keyword k
            JOIN evaluation e ON e.id = k.evaluation_id
            JOIN reservation r ON r.id = e.interviewee_reservation_id
            JOIN interview_room i ON i.id = r.room_id
            WHERE r.member_id IN (:memberIds) AND r.status <> 'CANCELED' AND k.code <> 'NONE' AND i.schedule_type = 'REGULAR'
            GROUP BY r.member_id, k.code
            """,
        nativeQuery = true,
    )
    fun countReceivedKeywords(memberIds: Collection<Long>): List<ReceivedKeywordCount>

    /** [findRoomInterviewers]를 여러 방에 대해 한 쿼리로 읽는다 */
    @Query(
        value =
            """
            SELECT r.room_id AS roomId, r.id AS reservationId, m.nickname AS nickname, m.avatar_id AS avatarId, r.status AS status,
                   (m.status = 'WITHDRAWN') AS withdrawn
            FROM reservation r JOIN member m ON m.id = r.member_id
            WHERE r.room_id IN (:roomIds) AND r.role = 'INTERVIEWER'
            ORDER BY r.id
            """,
        nativeQuery = true,
    )
    fun findRoomInterviewersByRooms(roomIds: Collection<Long>): List<RoomInterviewerRow>

    /**
     * 면접 기록용: 이 예약들이 면접자로 받았거나 면접관으로 낸 평가표의 키워드 전부.
     * 예약 ID는 한 역할에만 속하므로 두 목록에 같은 ID를 넘겨도 된다.
     */
    @Query(
        value =
            """
            SELECT e.interviewer_reservation_id AS interviewerReservationId, e.interviewee_reservation_id AS intervieweeReservationId,
                   k.code AS code
            FROM evaluation e JOIN evaluation_keyword k ON k.evaluation_id = e.id
            WHERE e.interviewee_reservation_id IN (:reservationIds) OR e.interviewer_reservation_id IN (:reservationIds)
            """,
        nativeQuery = true,
    )
    fun findKeywordRowsByReservations(reservationIds: Collection<Long>): List<EvaluationKeywordRow>
}
