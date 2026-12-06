package com.stash.feature.settings.libraryhealth

import com.stash.core.data.db.dao.LibraryArtDao
import com.stash.data.download.backfill.DownloadedArtBackfillScheduler
import com.stash.data.download.backfill.DownloadedArtBackfillState
import com.stash.data.download.backfill.DownloadedArtBackfillStateStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Library Health's "Missing album covers" row (#928): the count is read on
 * entry and re-read whenever a sweep finishes (its own or one the worker
 * ran), and the one ask is the scheduler's re-check-now — sentinels
 * included, which is the sweep's business, not the row's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MissingCoversViewModelTest {

    private val libraryArtDao = mockk<LibraryArtDao>(relaxed = true)
    private val scheduler = mockk<DownloadedArtBackfillScheduler>(relaxed = true)
    private val stateStore = MutableBackfillStateStore()
    private var created: MissingCoversViewModel? = null

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After fun tearDown() {
        // The ViewModel's scope (the init collector above all) must not
        // outlive the test's Main dispatcher — a resumption onto a reset
        // Main is an uncaught exception that fails the next test class.
        created?.let { vm -> runCatching { vm.viewModelScope.cancel() } }
        Dispatchers.resetMain()
    }

    private fun vm(): MissingCoversViewModel =
        MissingCoversViewModel(libraryArtDao, scheduler, stateStore).also { created = it }

    @Test fun `the count is read on entry`() {
        coEvery { libraryArtDao.countTracksWithoutCoverAddress() } returns 7

        val vm = vm()

        assertEquals(7, vm.missing.value)
    }

    @Test fun `a count that cannot be read leaves the row silent rather than wrong`() {
        coEvery { libraryArtDao.countTracksWithoutCoverAddress() } throws IllegalStateException("db locked")

        val vm = vm()

        assertNull(vm.missing.value)
    }

    @Test fun `a sweep that ends re-reads the count the row shows`() {
        coEvery { libraryArtDao.countTracksWithoutCoverAddress() } returnsMany listOf(9, 2)

        val vm = vm()
        assertEquals(9, vm.missing.value)

        stateStore.emit(DownloadedArtBackfillState.Done(addressed = 7, stillMissing = 2))

        assertEquals(2, vm.missing.value)
    }

    @Test fun `the button asks the scheduler to re-check every row now`() {
        coEvery { libraryArtDao.countTracksWithoutCoverAddress() } returns 4

        val vm = vm()
        vm.startBackfill()

        coVerify(exactly = 1) { scheduler.requestBackfillNow() }
    }
}

/** An in-memory [DownloadedArtBackfillStateStore] whose emissions a test can drive. */
private class MutableBackfillStateStore : DownloadedArtBackfillStateStore {
    private val backing = MutableStateFlow<DownloadedArtBackfillState>(DownloadedArtBackfillState.Idle)

    override val state: Flow<DownloadedArtBackfillState> = backing

    fun emit(state: DownloadedArtBackfillState) {
        backing.value = state
    }

    override suspend fun setRunning(processed: Int, total: Int) {
        backing.value = DownloadedArtBackfillState.Running(processed, total)
    }

    override suspend fun setDone(addressed: Int, stillMissing: Int) {
        backing.value = DownloadedArtBackfillState.Done(addressed, stillMissing)
    }

    override suspend fun setIdle() {
        backing.value = DownloadedArtBackfillState.Idle
    }
}
