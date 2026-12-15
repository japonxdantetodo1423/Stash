package com.stash.core.data.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaratulasSwitchRuleTest {

    @Test fun `turning off the last lit switch is refused`() {
        assertFalse(caratulasSwitchAllowed(newValue = false, otherOn = false))
    }

    @Test fun `turning one off while the other stays on is allowed`() {
        assertTrue(caratulasSwitchAllowed(newValue = false, otherOn = true))
    }

    @Test fun `turning a switch on is always allowed`() {
        assertTrue(caratulasSwitchAllowed(newValue = true, otherOn = false))
        assertTrue(caratulasSwitchAllowed(newValue = true, otherOn = true))
    }

    @Test fun `default transition id is fundido`() {
        assertEquals("fundido", CaratulasTransitions.DEFAULT_ID)
    }
}
