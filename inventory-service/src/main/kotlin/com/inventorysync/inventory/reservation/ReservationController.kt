package com.inventorysync.inventory.reservation

import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.util.UUID

data class CreateReservationRequest(
    @field:NotBlank val sku: String,
    @field:NotBlank val warehouseCode: String,
    @field:Min(1) @field:Max(1000) val quantity: Int,
)

@RestController
@RequestMapping("/reservations")
class ReservationController(private val reservationService: ReservationService) {

    @PostMapping
    fun create(@Valid @RequestBody request: CreateReservationRequest): ResponseEntity<ReservationView> {
        val reservation = reservationService.reserve(request.sku, request.warehouseCode, request.quantity)
        return ResponseEntity.created(URI.create("/reservations/${reservation.id}")).body(reservation)
    }

    @GetMapping("/{id}")
    fun get(@PathVariable id: UUID): ReservationView = reservationService.get(id)

    @PostMapping("/{id}/cancel")
    fun cancel(@PathVariable id: UUID): ReservationView = reservationService.cancel(id)
}
