package com.depromeet.core.reservation.web

import com.depromeet.core.reservation.service.AdminRoom

data class AdminInterviewRoomListResponse(
    val items: List<AdminRoom>,
)
