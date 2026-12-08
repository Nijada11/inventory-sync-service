package com.inventorysync.inventory

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

/**
 * Starts a real PostgreSQL in Docker for the tests. @ServiceConnection tells Spring Boot to
 * point the datasource at this container automatically (no URL/port configuration needed).
 * We test against the same database we run in production: H2 would not behave the same way
 * for locking and constraints, which is exactly what we want to test here.
 */
@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {
    @Bean
    @ServiceConnection
    fun postgresContainer(): PostgreSQLContainer = PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))
}
