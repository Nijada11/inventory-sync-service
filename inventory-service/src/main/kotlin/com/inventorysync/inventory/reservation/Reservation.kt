package com.inventorysync.inventory.reservation

import com.inventorysync.inventory.catalog.Product
import com.inventorysync.inventory.catalog.Warehouse
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.FetchType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table
import jakarta.persistence.Version
import org.springframework.data.jpa.repository.JpaRepository
import java.time.Instant
import java.util.UUID

enum class ReservationStatus { ACTIVE, CANCELLED }

@Entity
@Table(name = "reservations")
class Reservation(
    @Id
    val id: UUID,

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "product_id", updatable = false)
    val product: Product,

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "warehouse_id", updatable = false)
    val warehouse: Warehouse,

    @Column(nullable = false, updatable = false)
    val quantity: Int,

    @Column(name = "created_at", nullable = false, updatable = false)
    val createdAt: Instant,
) {
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var status: ReservationStatus = ReservationStatus.ACTIVE
        protected set

    @Column(name = "cancelled_at")
    var cancelledAt: Instant? = null
        protected set

    /**
     * Nullable on purpose: Spring Data uses "version == null" to know the entity is new
     * (we assign the UUID ourselves, so it cannot use "id == null" for that).
     */
    @Version
    var version: Long? = null
        protected set

    fun cancel(now: Instant) {
        check(status == ReservationStatus.ACTIVE) { "Reservation $id is not active" }
        status = ReservationStatus.CANCELLED
        cancelledAt = now
    }
}

interface ReservationRepository : JpaRepository<Reservation, UUID>
