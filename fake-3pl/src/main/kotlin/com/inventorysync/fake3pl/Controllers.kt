package com.inventorysync.fake3pl

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Duration
import java.util.UUID

data class PlaceOrderRequest(val orderId: UUID, val sku: String, val quantity: Int)

/** The partner API our inventory-service calls (through its outbox). */
@RestController
class OrderController(private val warehouse: Warehouse, private val sender: WebhookSender) {

    @PostMapping("/orders")
    fun placeOrder(@RequestBody request: PlaceOrderRequest): ResponseEntity<Map<String, Any>> =
        respond(request.orderId, warehouse.placeOrder(request.orderId, request.sku, request.quantity))

    @PostMapping("/orders/{orderId}/cancel")
    fun cancelOrder(@PathVariable orderId: UUID): ResponseEntity<Map<String, Any>> =
        respond(orderId, warehouse.cancelOrder(orderId))

    @GetMapping("/stock")
    fun stock(): StockList = warehouse.stockList()

    private fun respond(orderId: UUID, result: OrderResult): ResponseEntity<Map<String, Any>> = when (result) {
        is OrderResult.Accepted -> {
            // Our stock changed, so tell the shop (through the same chaotic webhook channel).
            result.event?.let(sender::publish)
            ResponseEntity.ok(mapOf("orderId" to orderId, "duplicate" to (result.event == null)))
        }
        is OrderResult.Rejected ->
            ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(mapOf("orderId" to orderId, "error" to result.reason))
    }
}

/** Lets you trigger an outage by hand during a demo: curl -X POST 'localhost:8081/admin/outage?seconds=60' */
@RestController
class AdminController(private val outage: Outage, private val warehouse: Warehouse) {

    /** Changes stock WITHOUT sending a webhook (a miscount nobody reported). Reconciliation should catch it. */
    @PostMapping("/admin/silent-adjust")
    fun silentAdjust(@RequestParam sku: String, @RequestParam delta: Int): Map<String, Any> {
        val event = warehouse.adjust(sku, delta)
        return mapOf("sku" to sku, "quantity" to event.quantity, "webhookSent" to false)
    }

    @PostMapping("/admin/outage")
    fun startOutage(@RequestParam(defaultValue = "30") seconds: Long): Map<String, Any> {
        outage.start(Duration.ofSeconds(seconds))
        return mapOf("down" to true, "seconds" to seconds)
    }

    @DeleteMapping("/admin/outage")
    fun stopOutage(): Map<String, Any> {
        outage.stop()
        return mapOf("down" to false)
    }
}
