package com.depromeet.core.interview.grpc

import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GrpcAuthProperties::class)
class GrpcServerConfig
