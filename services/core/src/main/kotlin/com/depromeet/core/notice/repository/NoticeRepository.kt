package com.depromeet.core.notice.repository

import com.depromeet.core.notice.domain.Notice
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query

interface NoticeRepository : JpaRepository<Notice, Long> {
    /** 목록: 최신순, 같은 시각이면 id가 큰 쪽이 먼저 */
    fun findAllByOrderByCreatedAtDescIdDesc(): List<Notice>

    /** 배너: 고정된 공지가 있으면 그중 최신, 없으면 전체 중 최신 (LOB-09). 공지가 없으면 null */
    fun findFirstByOrderByPinnedDescCreatedAtDescIdDesc(): Notice?

    /** 감사 로그에 남길 전후 값이 맞도록 잠그고 읽는다 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select n from Notice n where n.id = :id")
    fun findByIdForUpdate(id: Long): Notice?
}
