package com.depromeet.core.global.schedule

import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling

/** 주기 작업을 켠다. 작업마다 `*.enabled` 속성으로 따로 끈다(테스트는 모두 끄고 서비스를 직접 부른다) */
@Configuration
@EnableScheduling
class SchedulingConfig
