package com.inventorysync.inventory.catalog

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository

@Entity
@Table(name = "products")
class Product(
    @Column(nullable = false, unique = true)
    val sku: String,

    @Column(nullable = false)
    var name: String,

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,
)

@Entity
@Table(name = "warehouses")
class Warehouse(
    @Column(nullable = false, unique = true)
    val code: String,

    @Column(nullable = false)
    var name: String,

    /** True if the warehouse is run by the external partner (3PL): reservations there are forwarded to it. */
    @Column(nullable = false)
    val external: Boolean = false,

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,
)

interface ProductRepository : JpaRepository<Product, Long> {
    fun findBySku(sku: String): Product?
}

interface WarehouseRepository : JpaRepository<Warehouse, Long> {
    fun findByCode(code: String): Warehouse?
}
