package com.stash.core.data.prefs

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A plain in-memory [CaratulasTransitionPreference], so the undo runs without a DataStore. */
private class FakeCaratulas : CaratulasTransitionPreference {
    val master = MutableStateFlow(true)
    val inApp = MutableStateFlow(true)
    val widgets = MutableStateFlow(true)
    val keep = MutableStateFlow(false)
    val id = MutableStateFlow(CaratulasTransitions.DEFAULT_ID)

    override val masterEnabled: Flow<Boolean> = master
    override val enabledInApp: Flow<Boolean> = inApp
    override val enabledWidgetsSystem: Flow<Boolean> = widgets
    override val keepWithoutCrossfade: Flow<Boolean> = keep
    override val selectedTransitionId: Flow<String> = id

    override suspend fun setMasterEnabled(value: Boolean) { master.value = value }
    override suspend fun setEnabledInApp(value: Boolean) { inApp.value = value }
    override suspend fun setEnabledWidgetsSystem(value: Boolean) { widgets.value = value }
    override suspend fun setKeepWithoutCrossfade(value: Boolean) { keep.value = value }
    override suspend fun setSelectedTransitionId(value: String) { id.value = value }
}

/**
 * The Deshacer coordinator (punto 1): every change records the previous state first, one undo
 * brings exactly that state back (the newest snapshot first, LIFO), and the stack never grows
 * past its fixed capacity.
 */
class CaratulasUndoTest {

    @Test fun `undo restores the state before the last change`() = runBlocking {
        val prefs = FakeCaratulas()
        val undo = CaratulasUndo(prefs)
        assertFalse(undo.canUndo.value)
        assertEquals(false, undo.undo()) // nothing recorded yet: nothing restored

        undo.rememberCurrent()
        prefs.id.value = "empuje_vertical"
        prefs.master.value = false
        assertTrue(undo.canUndo.value)

        assertTrue(undo.undo())
        assertEquals(CaratulasTransitions.DEFAULT_ID, prefs.id.value)
        assertEquals(true, prefs.master.value)
        assertFalse(undo.canUndo.value)
    }

    @Test fun `undo walks back several changes newest first`() = runBlocking {
        val prefs = FakeCaratulas()
        val undo = CaratulasUndo(prefs)

        undo.rememberCurrent() // S1: the starting state
        prefs.inApp.value = false
        undo.rememberCurrent() // S2
        prefs.keep.value = true
        undo.rememberCurrent() // S3
        prefs.id.value = "cubo"

        assertTrue(undo.undo()) // S3: the pick's write comes off first
        assertEquals(CaratulasTransitions.DEFAULT_ID, prefs.id.value)
        assertEquals(true, prefs.keep.value)
        assertEquals(false, prefs.inApp.value)
        assertTrue(undo.undo()) // S2
        assertEquals(false, prefs.keep.value)
        assertEquals(false, prefs.inApp.value)
        assertTrue(undo.undo()) // S1: back to the start
        assertEquals(true, prefs.inApp.value)
        assertFalse(undo.canUndo.value)
    }

    @Test fun `the stack never grows past its fixed capacity`() = runBlocking {
        val prefs = FakeCaratulas()
        val undo = CaratulasUndo(prefs)
        assertEquals(CaratulasTransitions.DEFAULT_ID, prefs.id.value)

        // Fifteen recorded rounds: the ten newest snapshots stay, the five oldest fall off.
        repeat(CaratulasUndo.CARATULAS_UNDO_CAPACITY + 5) { round ->
            undo.rememberCurrent()
            prefs.id.value = "t$round"
        }

        var undone = 0
        while (undo.undo()) undone++
        assertEquals(CaratulasUndo.CARATULAS_UNDO_CAPACITY, undone)
        // The last restorable snapshot is the one recorded before round five's write.
        assertEquals("t${CaratulasUndo.CARATULAS_UNDO_CAPACITY - 5}", prefs.id.value)
        assertFalse(undo.canUndo.value)
    }

    @Test fun `the capacity constant stays at ten`() {
        assertEquals(10, CaratulasUndo.CARATULAS_UNDO_CAPACITY)
    }
}
