package com.depromeet.core.reservation.repository

import com.depromeet.core.reservation.domain.RoomRequest
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant

interface RoomRequestRepository : JpaRepository<RoomRequest, Long> {
    /** 한 주 `[from, to)`의 접수 수. `idx_room_request_member_created`를 탄다 */
    fun countByMemberIdAndCreatedAtGreaterThanEqualAndCreatedAtLessThan(
        memberId: Long,
        from: Instant,
        to: Instant,
    ): Long

    /** 운영자 목록. 오래 기다린 요청부터 본다 */
    fun findAllByOrderByCreatedAtAscIdAsc(): List<RoomRequest>

    /** 검토 시작과 방 연결이 같은 요청을 동시에 바꾸지 않도록 행을 잠그고 읽는다 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from RoomRequest r where r.id = :id")
    fun findByIdForUpdate(id: Long): RoomRequest?

    /** 탈퇴 트랜잭션에서, 회원 행을 FOR UPDATE로 잠근 뒤에 부른다 (ADR-0024). 사유에 개인정보가 있을 수 있어 행째 지운다 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from RoomRequest r where r.memberId = :memberId")
    fun deleteAllByMemberId(memberId: Long): Int
}
