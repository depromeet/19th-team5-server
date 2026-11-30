package com.depromeet.core.member.domain

/** 아바타는 고정 목록이다. 종류가 늘면 V2의 ck_member_avatar_id와 함께 고친다 */
object Avatar {
    val IDS: Set<Int> = setOf(1, 2)

    fun isValid(id: Int): Boolean = id in IDS
}
