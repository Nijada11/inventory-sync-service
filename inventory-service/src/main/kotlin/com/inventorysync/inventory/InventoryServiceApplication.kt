package com.inventorysync.inventory

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.scheduling.annotation.EnableScheduling
import java.time.Clock

@SpringBootApplication
@EnableScheduling
@ConfigurationPropertiesScan
class InventoryServiceApplication {
    /** Injecting the clock (instead of calling Instant.now() everywhere) makes time controllable in tests. */
    @Bean
    fun clock(): Clock = Clock.systemUTC()
}

fun main(args: Array<String>) {
    runApplication<InventoryServiceApplication>(*args)
}
