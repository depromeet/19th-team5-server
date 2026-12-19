package com.depromeet.core.member.repository

import com.depromeet.core.member.domain.CareerLevel
import com.depromeet.core.member.domain.Member
import com.depromeet.core.member.domain.MemberStatus
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

interface MemberRepository : JpaRepository<Member, Long> {
    fun findByEmail(email: String): Member?

    /**
     * 이메일로 찾으면서 바로 잠근다 (비밀번호 재설정). 먼저 일반 조회로 읽고 id로 다시 잠그면, 잠금 조회는 이미 읽은 엔티티를
     * 새로고침하지 않아 그 사이 탈퇴해도 옛 상태가 남고, 저장할 때 탈퇴로 지운 이메일과 상태가 되살아난다.
     * 기다렸다가 풀리면 WHERE가 다시 평가되므로 그 사이 탈퇴해 이메일이 지워졌으면 null이다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Member m where m.email = :email")
    fun findByEmailForUpdate(email: String): Member?

    /** 비밀번호 변경·탈퇴·로그인 발급(ADR-0027)이 겹칠 때 해시 확인용. 재발급은 회원 행을 잠그지 않는다 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Member m where m.id = :id")
    fun findByIdForUpdate(id: Long): Member?

    /**
     * 서류를 쓰는 트랜잭션이 맨 앞에서 부른다 (ADR-0035). 탈퇴(FOR UPDATE)와는 서로 기다리고, 서류 쓰기끼리는 기다리지 않는다.
     * 기다렸다가 풀리면 커밋된 최신 행을 읽으므로 그 사이 탈퇴했으면 WITHDRAWN이 보인다
     */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select m from Member m where m.id = :id")
    fun findByIdForShare(id: Long): Member?

    /**
     * 예약을 만드는 트랜잭션이 맨 앞에서 부른다 (ADR-0036). `FOR NO KEY UPDATE`를 직접 쓴다.
     * 방 취소가 환불 때 회원 행에 잡는 `FOR KEY SHARE`와 함께 잡히므로 서로 기다리지 않는다.
     * `findByIdForUpdate`(`FOR UPDATE`)로 대신하면 예약과 방 취소가 교착한다.
     */
    @Query(value = "SELECT * FROM member WHERE id = :id FOR NO KEY UPDATE", nativeQuery = true)
    fun findByIdForReservation(id: Long): Member?

    /**
     * 노쇼 경고 1회를 쌓는다 (MEM-11). 2회가 되면 [restrictedUntil]까지 제한하고, 제한 중의 경고는 기간을 늘리지 않는다.
     * 지난 제한이 있으면 1회부터 다시 센다. 자기 컬럼만 쓰는 UPDATE 한 문장이다 (ADR-0026).
     * 탈퇴한 회원은 바뀌지 않는다. 방 행보다 회원 행을 먼저 잠근 트랜잭션에서 부른다 (ADR-0036).
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        value =
            """
            UPDATE member SET
                warning_count = CASE WHEN restricted_until <= :now THEN 1 ELSE warning_count + 1 END,
                restricted_until = CASE
                    WHEN restricted_until > :now THEN restricted_until
                    WHEN restricted_until <= :now THEN NULL
                    WHEN warning_count >= 1 THEN CAST(:restrictedUntil AS TIMESTAMPTZ)
                END,
                updated_at = :now
            WHERE id = :id AND status <> 'WITHDRAWN'
            """,
        nativeQuery = true,
    )
    fun addNoShowWarning(
        id: Long,
        now: Instant,
        restrictedUntil: Instant,
    )

    /**
     * 프로필이 비어 있을 때만 닉네임·아바타와 경력 구분(선택, null이면 비워 둔다)을 한 번에 저장한다 (ADR-0022).
     * 동시에 두 요청이 와도 두 번째 UPDATE는 커밋된 첫 값을 보고 0을 돌려준다. 잠그지 않아도 한 번만 저장된다.
     */
    @Transactional
    @Modifying(clearAutomatically = true)
    @Query(
        """
        update Member m
        set m.nickname = :nickname, m.avatarId = :avatarId, m.careerLevel = :careerLevel, m.updatedAt = :now
        where m.id = :id and m.nickname is null and m.status <> com.depromeet.core.member.domain.MemberStatus.WITHDRAWN
        """,
    )
    fun onboard(
        id: Long,
        nickname: String,
        avatarId: Short,
        careerLevel: CareerLevel?,
        now: Instant,
    ): Int

    /**
     * 보낸 프로필 값만 바꾼다. null 인자는 「바꾸지 않음」이다 (ADR-0034). 엔티티로 저장하면 모든 컬럼을 다시 써서
     * 그 사이 커밋된 비밀번호 변경을 되돌리거나 탈퇴한 회원을 되살린다 (ADR-0026).
     * 온보딩을 마쳤고 탈퇴하지 않은 회원만 바뀐다. 아니면 0을 돌려준다.
     */
    @Transactional
    @Modifying(clearAutomatically = true)
    @Query(
        """
        update Member m
        set m.avatarId = coalesce(:avatarId, m.avatarId),
            m.careerLevel = coalesce(:careerLevel, m.careerLevel),
            m.updatedAt = :now
        where m.id = :id and m.nickname is not null and m.status <> com.depromeet.core.member.domain.MemberStatus.WITHDRAWN
        """,
    )
    fun changeProfile(
        id: Long,
        avatarId: Short?,
        careerLevel: CareerLevel?,
        now: Instant,
    ): Int

    /**
     * 검증에 쓴 해시가 아직 그대로일 때만 바꾼다 (ADR-0012).
     * 그 사이 비밀번호가 바뀌었으면 0을 돌려주고 아무것도 바꾸지 않는다.
     */
    @Transactional
    @Modifying(clearAutomatically = true)
    @Query(
        """
        update Member m set m.passwordHash = :newHash, m.updatedAt = :now
        where m.id = :id and m.passwordHash = :oldHash
        """,
    )
    fun updatePasswordHashIfUnchanged(
        id: Long,
        oldHash: String,
        newHash: String,
        now: Instant,
    ): Int
}
