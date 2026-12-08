package com.inventorysync.inventory.stock

import com.inventorysync.inventory.catalog.Product
import com.inventorysync.inventory.catalog.Warehouse
import com.inventorysync.inventory.common.InsufficientStockException
import jakarta.persistence.Column
import jakarta.persistence.Embeddable
import jakarta.persistence.EmbeddedId
import jakarta.persistence.Entity
import jakarta.persistence.FetchType
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.MapsId
import jakarta.persistence.Table
import jakarta.persistence.Version
import java.io.Serializable
import java.time.Instant

/** Composite primary key: one stock row per (product, warehouse). */
@Embeddable
data class StockId(
    @Column(name = "product_id") val productId: Long,
    @Column(name = "warehouse_id") val warehouseId: Long,
) : Serializable

@Entity
@Table(name = "stock")
class Stock(
    @EmbeddedId
    val id: StockId,

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @MapsId("productId")
    @JoinColumn(name = "product_id")
    val product: Product,

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @MapsId("warehouseId")
    @JoinColumn(name = "warehouse_id")
    val warehouse: Warehouse,

    quantity: Int,
) {
    @Column(nullable = false)
    var quantity: Int = quantity
        protected set

    /**
     * Optimistic locking. Hibernate adds "and version = ?" to every UPDATE of this row and
     * increments the value. If another transaction updated the row after we read it, the UPDATE
     * matches 0 rows and Hibernate throws an OptimisticLockException instead of silently
     * overwriting the other transaction's change (the "lost update" problem).
     */
    @Version
    @Column(nullable = false)
    var version: Long = 0
        protected set

    /** occurredAt of the newest 3PL snapshot applied to this row. */
    @Column(name = "last_synced_at")
    var lastSyncedAt: Instant? = null
        protected set

    /** The business rule lives in the entity: stock can never go below zero. */
    fun reserve(units: Int) {
        require(units > 0) { "units must be positive" }
        if (quantity < units) throw InsufficientStockException(product.sku, warehouse.code, requested = units, available = quantity)
        quantity -= units
    }

    fun release(units: Int) {
        require(units > 0) { "units must be positive" }
        quantity += units
    }

    /**
     * Applies an absolute stock level reported by the 3PL, unless we already applied a newer one.
     * Returns false for an out-of-order (stale) snapshot. Because snapshots are absolute values,
     * skipping an old one loses nothing: the newer one we already have contains the latest truth.
     */
    fun applySnapshot(newQuantity: Int, occurredAt: Instant): Boolean {
        require(newQuantity >= 0) { "quantity must not be negative" }
        val last = lastSyncedAt
        if (last != null && !occurredAt.isAfter(last)) return false
        quantity = newQuantity
        lastSyncedAt = occurredAt
        return true
    }
}
