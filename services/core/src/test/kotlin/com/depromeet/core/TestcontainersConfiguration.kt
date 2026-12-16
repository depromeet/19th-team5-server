package com.depromeet.core

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {
    @Bean
    @ServiceConnection
    fun postgresContainer(): PostgreSQLContainer {
        val container = PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))
        // 성능 실험에서만 DB 컨테이너 CPU·메모리를 고정한다. 환경 변수가 없으면 제한하지 않는다.
        val cpus = System.getenv("EXPERIMENT_DB_CPUS")?.toDouble()
        val memoryMb = System.getenv("EXPERIMENT_DB_MEMORY_MB")?.toLong()
        if (cpus != null || memoryMb != null) {
            container.withCreateContainerCmdModifier { cmd ->
                val host = cmd.hostConfig!!
                cpus?.let { host.withNanoCPUs((it * 1_000_000_000).toLong()) }
                memoryMb?.let {
                    host.withMemory(it * 1024 * 1024)
                    host.withMemorySwap(it * 1024 * 1024)
                }
            }
        }
        return container
    }
}
