package com.inventorysync.inventory

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.util.UUID

/**
 * Base class for tests that need the full application + a real database.
 * All subclasses share the same Spring context (and therefore one Postgres container),
 * because Spring caches contexts with an identical configuration.
 *
 * Each test creates its own uniquely named products, so tests never interfere with each other
 * and we don't need to clean the database between tests.
 *
 * The fake 3PL HTTP server is started once here (not per test class): if test classes used
 * different properties, Spring would build a second context and a second Postgres container.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestcontainersConfiguration::class)
abstract class IntegrationTest {

    companion object {
        val threePl = ThreePlStub()

        @JvmStatic
        @DynamicPropertySource
        fun threePlProperties(registry: DynamicPropertyRegistry) {
            registry.add("inventory.three-pl.base-url") { threePl.baseUrl }
        }
    }

    @Autowired
    protected lateinit var jdbc: JdbcTemplate

    /**
     * Creates a product with [quantity] units in a fresh warehouse and returns (sku, warehouseCode).
     * [external] = true makes it a 3PL warehouse (reservations there go through the outbox).
     */
    protected fun givenStock(quantity: Int, external: Boolean = false): Pair<String, String> {
        val suffix = UUID.randomUUID().toString().take(8)
        val sku = "SKU-$suffix"
        val warehouseCode = "WH-$suffix"
        val productId = jdbc.queryForObject(
            "insert into products (sku, name) values (?, ?) returning id", Long::class.java, sku, "Test product $suffix",
        )
        val warehouseId = jdbc.queryForObject(
            "insert into warehouses (code, name, external) values (?, ?, ?) returning id",
            Long::class.java, warehouseCode, "Test warehouse", external,
        )
        jdbc.update("insert into stock (product_id, warehouse_id, quantity) values (?, ?, ?)", productId, warehouseId, quantity)
        return sku to warehouseCode
    }

    protected fun quantityOf(sku: String, warehouseCode: String): Int = jdbc.queryForObject(
        """
        select s.quantity from stock s
        join products p on p.id = s.product_id
        join warehouses w on w.id = s.warehouse_id
        where p.sku = ? and w.code = ?
        """.trimIndent(),
        Int::class.java, sku, warehouseCode,
    )!!

    protected fun reservationCount(sku: String): Int = jdbc.queryForObject(
        "select count(*) from reservations r join products p on p.id = r.product_id where p.sku = ?",
        Int::class.java, sku,
    )!!

    protected fun givenProductOnly(): String {
        val sku = "SKU-" + UUID.randomUUID().toString().take(8)
        jdbc.update("insert into products (sku, name) values (?, ?)", sku, "Test product")
        return sku
    }

    protected fun givenExternalWarehouse(): String {
        val code = "3PL-" + UUID.randomUUID().toString().take(8)
        jdbc.update("insert into warehouses (code, name, external) values (?, ?, true)", code, "Test 3PL")
        return code
    }
}
