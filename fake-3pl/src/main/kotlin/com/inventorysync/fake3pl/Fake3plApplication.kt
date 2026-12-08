package com.inventorysync.fake3pl

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.scheduling.annotation.EnableScheduling
import java.time.Clock
import java.time.Duration

@ConfigurationProperties("fake3pl")
data class Fake3plProperties(
    val warehouseCode: String,
    val webhookUrl: String,
    val initialStock: List<InitialStock> = emptyList(),
    val simulation: Simulation = Simulation(),
    val chaos: Chaos = Chaos(),
) {
    data class InitialStock(val sku: String, val quantity: Int)
    data class Simulation(val enabled: Boolean = true, val activityIntervalMs: Long = 3000)
    data class Chaos(
        val duplicateProbability: Double = 0.0,
        val outOfOrderProbability: Double = 0.0,
        val lostProbability: Double = 0.0,
        val outageProbability: Double = 0.0,
        val outageDuration: Duration = Duration.ofSeconds(20),
    )
}

@SpringBootApplication
@EnableScheduling
@ConfigurationPropertiesScan
class Fake3plApplication {
    @Bean
    fun clock(): Clock = Clock.systemUTC()
}

fun main(args: Array<String>) {
    runApplication<Fake3plApplication>(*args)
}
