package com.depromeet.core.global.schedule

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler

/**
 * 주기 작업을 켠다. 작업마다 `*.enabled` 속성으로 따로 끈다(테스트는 모두 끄고 서비스를 직접 부른다).
 * 알림 작업은 스레드를 따로 쓴다. 알림이 방·예약 잠금을 기다리는 동안 노쇼 확정과 인원 검사가 밀리면 안 된다.
 * 나머지 작업은 `taskScheduler` 한 스레드에서 차례로 돈다. 스케줄러 빈을 직접 만들면 Spring Boot가 만들지 않아 둘 다 선언한다
 */
@Configuration
@EnableScheduling
class SchedulingConfig {
    @Bean
    fun taskScheduler(): ThreadPoolTaskScheduler = singleThread("scheduling-")

    @Bean(NOTIFICATION_SCHEDULER)
    fun notificationTaskScheduler(): ThreadPoolTaskScheduler = singleThread("notification-scheduling-")

    private fun singleThread(prefix: String) =
        ThreadPoolTaskScheduler().apply {
            poolSize = 1
            setThreadNamePrefix(prefix)
        }

    companion object {
        const val NOTIFICATION_SCHEDULER = "notificationTaskScheduler"
    }
}
