package com.depromeet.core.resume.storage

import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile
import java.nio.file.Path

/**
 * 로컬 S3와 같은 SeaweedFS 컨테이너 (compose와 같은 이미지·identity 파일, ADR-0045).
 * 액세스 키는 [ACCESS_KEY], 시크릿은 [SECRET_KEY]다.
 */
class SeaweedFsContainer : GenericContainer<SeaweedFsContainer>(DockerImageName.parse("chrislusf/seaweedfs:4.57")) {
    init {
        withExposedPorts(S3_PORT)
        withCopyFileToContainer(
            MountableFile.forHostPath(Path.of("../../docker/seaweedfs/s3.json").toAbsolutePath().normalize()),
            "/etc/seaweedfs/s3.json",
        )
        withCommand("server", "-s3", "-s3.config=/etc/seaweedfs/s3.json", "-dir=/data")
    }

    val s3Port: Int get() = getMappedPort(S3_PORT)
    val s3Endpoint: String get() = "http://$host:$s3Port"
    val publicS3Host: String get() = if (host == "localhost") "127.0.0.1" else host
    val publicS3Endpoint: String get() = "http://$publicS3Host:$s3Port"

    companion object {
        const val S3_PORT = 8333
        const val ACCESS_KEY = "test"
        const val SECRET_KEY = "testtesttest"
    }
}
