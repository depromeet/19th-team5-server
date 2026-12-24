package com.depromeet.core.notification.service

import org.springframework.context.ApplicationEventPublisher

/** 알림을 저장한 트랜잭션에서 발행한다. 커밋된 뒤에만 알려야 하므로 `@TransactionalEventListener`로 받는다 */
data class NotificationCreated(
    val memberIds: List<Long>,
)

/** 만든 알림이 없으면 발행하지 않는다 */
fun ApplicationEventPublisher.publishCreated(memberIds: List<Long>) {
    if (memberIds.isNotEmpty()) publishEvent(NotificationCreated(memberIds))
}
