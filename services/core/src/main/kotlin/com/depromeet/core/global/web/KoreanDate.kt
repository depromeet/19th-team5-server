package com.depromeet.core.global.web

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private val KOREA = ZoneId.of("Asia/Seoul")

/** 한국 날짜가 시작하는 시각 (COM-01) */
fun LocalDate.startInKorea(): Instant = atStartOfDay(KOREA).toInstant()
