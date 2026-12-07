package com.depromeet.core.reservation.repository

import com.depromeet.core.reservation.domain.RoomRequest
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import java.time.Instant

interface RoomRequestRepository : JpaRepository<RoomRequest, Long> {
    /** 이번 주 접수 수. `idx_room_request_member_created`를 탄다 */
    fun countByMemberIdAndCreatedAtGreaterThanEqual(
        memberId: Long,
        from: Instant,
    ): Long

    /** 운영자 목록. 오래 기다린 요청부터 본다 */
    fun findAllByOrderByCreatedAtAscIdAsc(): List<RoomRequest>

    /** 검토 시작과 방 연결이 같은 요청을 동시에 바꾸지 않도록 행을 잠그고 읽는다 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from RoomRequest r where r.id = :id")
    fun findByIdForUpdate(id: Long): RoomRequest?
}
