package com.inventorysync.inventory

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.databind.ObjectMapper
import kotlin.test.assertEquals

/** Tests the HTTP API end to end: JSON in, JSON out, status codes, real database. */
class ReservationApiTest : IntegrationTest() {

    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var objectMapper: ObjectMapper

    @Test
    fun `GET stock returns quantity per warehouse and total`() {
        val (sku, warehouse) = givenStock(quantity = 7)

        mockMvc.perform(get("/stock/{sku}", sku))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.sku").value(sku))
            .andExpect(jsonPath("$.totalQuantity").value(7))
            .andExpect(jsonPath("$.warehouses[0].warehouseCode").value(warehouse))
            .andExpect(jsonPath("$.warehouses[0].quantity").value(7))
    }

    @Test
    fun `GET stock for an unknown SKU returns 404`() {
        mockMvc.perform(get("/stock/{sku}", "DOES-NOT-EXIST"))
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.status").value(404))
    }

    @Test
    fun `reserving decreases stock and cancelling gives it back`() {
        val (sku, warehouse) = givenStock(quantity = 10)

        val id = reserve(sku, warehouse, quantity = 4)
            .andExpect(status().isCreated)
            .andExpect(header().exists("Location"))
            .andExpect(jsonPath("$.status").value("ACTIVE"))
            .andExpect(jsonPath("$.quantity").value(4))
            .andReturn().response.contentAsString
            .let { objectMapper.readTree(it)["id"].asString() }
        assertEquals(6, quantityOf(sku, warehouse))

        mockMvc.perform(post("/reservations/{id}/cancel", id))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("CANCELLED"))
        assertEquals(10, quantityOf(sku, warehouse))

        // Cancelling again is harmless (idempotent): same answer, stock unchanged.
        mockMvc.perform(post("/reservations/{id}/cancel", id))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("CANCELLED"))
        assertEquals(10, quantityOf(sku, warehouse))
    }

    @Test
    fun `reserving more than available returns 409 and changes nothing`() {
        val (sku, warehouse) = givenStock(quantity = 2)

        reserve(sku, warehouse, quantity = 3)
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.title").value("Insufficient stock"))
            .andExpect(jsonPath("$.available").value(2))
        assertEquals(2, quantityOf(sku, warehouse))
        assertEquals(0, reservationCount(sku))
    }

    @Test
    fun `invalid requests return 400`() {
        val (sku, warehouse) = givenStock(quantity = 2)

        reserve(sku, warehouse, quantity = 0).andExpect(status().isBadRequest)
        reserve(" ", warehouse, quantity = 1).andExpect(status().isBadRequest)
        mockMvc.perform(post("/reservations").contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isBadRequest)
    }

    @Test
    fun `cancelling an unknown reservation returns 404`() {
        mockMvc.perform(post("/reservations/{id}/cancel", "00000000-0000-0000-0000-000000000000"))
            .andExpect(status().isNotFound)
    }

    private fun reserve(sku: String, warehouseCode: String, quantity: Int) = mockMvc.perform(
        post("/reservations")
            .contentType(MediaType.APPLICATION_JSON)
            .content("""{"sku":"$sku","warehouseCode":"$warehouseCode","quantity":$quantity}"""),
    )
}
