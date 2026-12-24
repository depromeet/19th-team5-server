package com.depromeet.core.notification

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.global.schedule.NotificationCleanupScheduler
import com.depromeet.core.global.schedule.NotificationScheduler
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.scheduling.TaskScheduler
import org.springframework.scheduling.annotation.Scheduled
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 알림 작업이 잠금을 기다려도 노쇼 확정·인원 검사가 밀리지 않아야 한다 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class NotificationSchedulerThreadTest {
    @Autowired lateinit var beans: BeanFactory

    @Test
    fun `알림 스레드가 막혀도 기본 스케줄러는 돈다`() {
        val release = CountDownLatch(1)
        val ran = CountDownLatch(1)
        try {
            scheduler("notificationTaskScheduler").schedule({ release.await() }, Instant.now())
            scheduler("taskScheduler").schedule({ ran.countDown() }, Instant.now())

            assertThat(ran.await(5, TimeUnit.SECONDS)).isTrue()
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `알림 작업은 전용 스케줄러에서 돈다`() {
        listOf(NotificationScheduler::class, NotificationCleanupScheduler::class).forEach { type ->
            val scheduled = type.java.getMethod("run").getAnnotation(Scheduled::class.java)
            assertThat(scheduled.scheduler).isEqualTo("notificationTaskScheduler")
        }
    }

    private fun scheduler(name: String) = beans.getBean(name, TaskScheduler::class.java)
}
