package com.depromeet.core.reservation.repository

import com.depromeet.core.reservation.domain.InterviewQuestion
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query

interface InterviewQuestionRepository : JpaRepository<InterviewQuestion, Long> {
    /** 면접관 한 명이 면접자 한 명을 위해 준비한 질문을 화면 순서대로 */
    fun findAllByInterviewerReservationIdAndIntervieweeReservationIdOrderByPosition(
        interviewerReservationId: Long,
        intervieweeReservationId: Long,
    ): List<InterviewQuestion>

    /** 목록 전체를 바꾸려고 기존 질문을 지운다. 새 질문을 넣기 전에 DB에 반영한다 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
        "delete from InterviewQuestion q where q.interviewerReservationId = :interviewerReservationId " +
            "and q.intervieweeReservationId = :intervieweeReservationId",
    )
    fun deleteSheet(
        interviewerReservationId: Long,
        intervieweeReservationId: Long,
    ): Int
}
