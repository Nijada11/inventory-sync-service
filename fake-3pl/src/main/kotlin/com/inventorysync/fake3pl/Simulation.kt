package com.inventorysync.fake3pl

import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.ThreadLocalRandom

/** Random warehouse activity, so stock changes on the 3PL side even when nobody orders anything. */
@Component
@ConditionalOnProperty(prefix = "fake3pl.simulation", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class Simulation(
    private val warehouse: Warehouse,
    private val sender: WebhookSender,
    private val outage: Outage,
    private val properties: Fake3plProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${fake3pl.simulation.activity-interval-ms:3000}")
    fun tick() {
        val random = ThreadLocalRandom.current()
        if (!outage.isDown() && random.nextDouble() < properties.chaos.outageProbability) {
            outage.start(properties.chaos.outageDuration)
        }
        val sku = warehouse.skus().randomOrNull() ?: return
        val (what, delta) = when (random.nextInt(3)) {
            0 -> "goods received" to random.nextInt(5, 21)
            1 -> "item damaged" to -1
            else -> "stock count correction" to random.nextInt(-2, 3)
        }
        val event = warehouse.adjust(sku, delta)
        log.info("Activity: {} for {} ({}{}) -> {}", what, sku, if (delta >= 0) "+" else "", delta, event.quantity)
        sender.publish(event)
    }
}
