package com.depromeet.core.reservation.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class RoomCapacityPolicyTest {
    @Test
    fun `1대2, 2대1, 2대2만 진행한다`() {
        assertThat(RoomCapacityPolicy.canRun(1, 2)).isTrue()
        assertThat(RoomCapacityPolicy.canRun(2, 1)).isTrue()
        assertThat(RoomCapacityPolicy.canRun(2, 2)).isTrue()
    }

    @Test
    fun `한쪽이 0명이거나 1대1이면 진행하지 않는다`() {
        assertThat(RoomCapacityPolicy.canRun(0, 0)).isFalse()
        assertThat(RoomCapacityPolicy.canRun(0, 2)).isFalse()
        assertThat(RoomCapacityPolicy.canRun(2, 0)).isFalse()
        assertThat(RoomCapacityPolicy.canRun(1, 1)).isFalse()
        assertThat(RoomCapacityPolicy.canRun(1, 0)).isFalse()
    }
}
