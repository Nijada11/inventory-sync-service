package com.inventorysync.fake3pl

import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import java.net.http.HttpClient
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.PriorityQueue
import java.util.concurrent.ThreadLocalRandom

/**
 * Delivers stock events to the inventory-service, and misbehaves on purpose like real partners do:
 *  - DUPLICATES: some events are sent twice.
 *  - OUT OF ORDER: some events are held back for a few seconds, so newer events overtake them.
 *  - OUTAGES: while "down", nothing is sent (deliveries pile up and go out afterwards).
 *  - LOST EVENTS: a few events are never sent at all. Only the nightly reconciliation notices.
 * Failed deliveries (e.g. inventory-service not running) are retried later, which is what real
 * partners do too, and which is another source of duplicates.
 */
@Component
class WebhookSender(
    private val properties: Fake3plProperties,
    private val outage: Outage,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private data class Delivery(val event: StockUpdateEvent, val sendAt: Instant, val attempt: Int, val label: String)

    private val queue = PriorityQueue<Delivery>(compareBy { it.sendAt })

    private val restClient = RestClient.builder()
        .requestFactory(
            JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build())
                .apply { setReadTimeout(Duration.ofSeconds(3)) },
        )
        .build()

    fun publish(event: StockUpdateEvent) {
        val chaos = properties.chaos
        val random = ThreadLocalRandom.current()
        val now = Instant.now(clock)
        if (random.nextDouble() < chaos.lostProbability) {
            log.warn("CHAOS: LOST event {} {}={} (it will never be sent)", event.eventId, event.sku, event.quantity)
            return
        }
        val delayed = random.nextDouble() < chaos.outOfOrderProbability
        val sendAt = if (delayed) now.plusSeconds(random.nextLong(4, 10)) else now
        enqueue(Delivery(event, sendAt, attempt = 1, label = if (delayed) "DELAYED (will arrive out of order)" else "normal"))
        if (random.nextDouble() < chaos.duplicateProbability) {
            enqueue(Delivery(event, sendAt.plusSeconds(random.nextLong(1, 6)), attempt = 1, label = "DUPLICATE"))
        }
    }

    @Synchronized
    private fun enqueue(delivery: Delivery) {
        queue.add(delivery)
    }

    @Synchronized
    private fun pollDue(): Delivery? {
        val head = queue.peek() ?: return null
        return if (!head.sendAt.isAfter(Instant.now(clock))) queue.poll() else null
    }

    @Scheduled(fixedDelay = 250)
    fun deliverDue() {
        if (outage.isDown()) return
        while (true) {
            val delivery = pollDue() ?: return
            send(delivery)
        }
    }

    private fun send(delivery: Delivery) {
        val event = delivery.event
        try {
            val response = restClient.post()
                .uri(properties.webhookUrl)
                .contentType(MediaType.APPLICATION_JSON)
                .body(event)
                .retrieve()
                .body(String::class.java)
            log.info("Sent [{}] {} {}={} at {} -> {}", delivery.label, event.eventId, event.sku, event.quantity, event.occurredAt, response)
        } catch (e: Exception) {
            val wait = Duration.ofSeconds(minOf(30L, 1L shl minOf(delivery.attempt, 5)))
            log.warn("Webhook {} failed (attempt {}): {}. Retrying in {}", event.eventId, delivery.attempt, e.message, wait)
            enqueue(delivery.copy(sendAt = Instant.now(clock).plus(wait), attempt = delivery.attempt + 1, label = "RETRY"))
        }
    }
}
