package com.depromeet.core.member.domain

/** 아바타는 고정 목록이다. 종류가 늘면 V2의 ck_member_avatar_id와 함께 고친다 */
object Avatar {
    val IDS: Set<Int> = setOf(1, 2)
    private val ORDERED_IDS: List<Int> = IDS.sorted()

    fun isValid(id: Int): Boolean = id in IDS

    /** 면접관 외형은 예약 ID로 고정 목록에서 고른다 (MEM-05). 회원의 원래 아바타는 바꾸지 않는다 */
    fun forInterviewer(reservationId: Long): Int = ORDERED_IDS[Math.floorMod(reservationId, ORDERED_IDS.size)]
}
