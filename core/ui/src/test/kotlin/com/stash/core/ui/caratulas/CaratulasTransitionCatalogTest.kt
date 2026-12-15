package com.stash.core.ui.caratulas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaratulasTransitionCatalogTest {

    @Test fun `catalog has twenty transitions with unique ids`() {
        assertEquals(20, CaratulasTransition.entries.size)
        assertEquals(20, CaratulasTransition.entries.map { it.id }.toSet().size)
    }

    @Test fun `fundido is the default`() {
        assertEquals(CaratulasTransition.FUNDIDO, CaratulasTransition.DEFAULT)
        assertEquals(CaratulasTransition.FUNDIDO, CaratulasTransition.fromId(null))
        assertEquals(CaratulasTransition.FUNDIDO, CaratulasTransition.fromId("fundido"))
    }

    @Test fun `unknown ids fall back to fundido`() {
        assertEquals(CaratulasTransition.FUNDIDO, CaratulasTransition.fromId("no-existe"))
        assertEquals(CaratulasTransition.FUNDIDO, CaratulasTransition.fromId(""))
    }

    @Test fun `ids round trip`() {
        CaratulasTransition.entries.forEach { transition ->
            assertEquals(transition, CaratulasTransition.fromId(transition.id))
        }
        assertTrue(CaratulasTransition.entries.all { it.id == it.id.trim().lowercase() })
    }

    @Test fun `every family is populated`() {
        CaratulasFamily.entries.forEach { family ->
            assertTrue(CaratulasTransition.entries.any { it.family == family })
        }
    }
}
