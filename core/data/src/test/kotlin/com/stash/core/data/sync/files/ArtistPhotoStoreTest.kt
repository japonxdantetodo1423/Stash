package com.stash.core.data.sync.files

import com.google.common.truth.Truth.assertThat
import java.io.File
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Wire-level tests for [ArtistPhotoStore] against MockWebServer: which
 * outcomes are permanent (a 4xx, a non-image body, an oversize one) — so the
 * row is stamped and the URL never re-fetched — and which are transient (a
 * 5xx, a dead connection) — so the next file pass retries them. Plus the
 * file-level contract: one file per artist, case-insensitively, replaced
 * whole rather than duplicated.
 */
class ArtistPhotoStoreTest {

    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val server = MockWebServer()

    private lateinit var store: ArtistPhotoStore

    @Before fun setUp() {
        store = ArtistPhotoStore(File(tmp.root, ArtistPhotoStore.DIR_NAME), OkHttpClient())
    }

    private fun url() = server.url("/photo.jpg").toString()

    private fun image(bytes: ByteArray, type: String = "image/jpeg") =
        MockResponse().setBody(Buffer().write(bytes)).setHeader("Content-Type", type)

    private fun savedFiles(): List<File> =
        storeDir().listFiles()?.filterNot { it.name.endsWith(".tmp") }.orEmpty()

    private fun storeDir() = File(tmp.root, ArtistPhotoStore.DIR_NAME)

    @Test
    fun `saves the bytes and returns the path`() = runTest {
        val bytes = ByteArray(1024) { (it % 251).toByte() }
        server.enqueue(image(bytes))

        val result = store.save("Aarne", url())

        assertThat(result).isInstanceOf(ArtistPhotoStore.Result.Saved::class.java)
        val path = (result as ArtistPhotoStore.Result.Saved).path
        assertThat(path).isEqualTo(store.fileFor("Aarne").absolutePath)
        assertThat(File(path).readBytes()).isEqualTo(bytes)
    }

    @Test
    fun `one file per artist regardless of case, like the row key`() {
        assertThat(store.fileFor("Aarne")).isEqualTo(store.fileFor("AARNE"))
        assertThat(store.fileFor("Aarne")).isNotEqualTo(store.fileFor("Kozak"))
    }

    @Test
    fun `a later save replaces the photo instead of adding one`() = runTest {
        server.enqueue(image(ByteArray(64) { 1 }))
        server.enqueue(image(ByteArray(64) { 2 }))

        val first = store.save("Aarne", url()) as ArtistPhotoStore.Result.Saved
        val second = store.save("Aarne", url()) as ArtistPhotoStore.Result.Saved

        assertThat(second.path).isEqualTo(first.path)
        assertThat(File(second.path).readBytes()).isEqualTo(ByteArray(64) { 2 })
        assertThat(savedFiles()).hasSize(1)
    }

    @Test
    fun `a 4xx is permanent and writes nothing`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))

        assertThat(store.save("Aarne", url())).isEqualTo(ArtistPhotoStore.Result.Permanent)
        assertThat(savedFiles()).isEmpty()
    }

    @Test
    fun `a 5xx is transient, for the next pass to retry`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503))

        assertThat(store.save("Aarne", url())).isEqualTo(ArtistPhotoStore.Result.Transient)
        assertThat(savedFiles()).isEmpty()
    }

    @Test
    fun `a dead connection is transient`() = runTest {
        val dead = MockWebServer()
        dead.start()
        val deadUrl = dead.url("/photo.jpg").toString()
        dead.shutdown()

        assertThat(store.save("Aarne", deadUrl)).isEqualTo(ArtistPhotoStore.Result.Transient)
    }

    @Test
    fun `a body that is not an image is permanent`() = runTest {
        server.enqueue(
            MockResponse().setBody("<html>nope</html>").setHeader("Content-Type", "text/html"),
        )

        assertThat(store.save("Aarne", url())).isEqualTo(ArtistPhotoStore.Result.Permanent)
        assertThat(savedFiles()).isEmpty()
    }

    @Test
    fun `an oversize body is permanent`() = runTest {
        server.enqueue(image(ByteArray(ArtistPhotoStore.MAX_BYTES + 1)))

        assertThat(store.save("Aarne", url())).isEqualTo(ArtistPhotoStore.Result.Permanent)
        assertThat(savedFiles()).isEmpty()
    }

    @Test
    fun `a blank url is permanent`() = runTest {
        assertThat(store.save("Aarne", "")).isEqualTo(ArtistPhotoStore.Result.Permanent)
    }
}
