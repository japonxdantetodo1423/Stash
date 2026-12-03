package com.stash.core.model

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The embedded-art provider's authority follows the build's real package
 * name (#928): the manifest registers `${applicationId}.embeddedart` and the
 * media-session builders address the same string. A fixed authority made the
 * debug APK refuse to install next to the official app
 * (INSTALL_FAILED_CONFLICTING_PROVIDER).
 */
class EmbeddedArtSourceTest {

    @Test
    fun `the authority is the release package until the app records its own`() {
        // The fallback keeps a release build working even if the app never
        // records its package name.
        assertThat(EmbeddedArtSource.systemArtAuthority).endsWith(EmbeddedArtSource.SYSTEM_ART_AUTHORITY_SUFFIX)
    }

    @Test
    fun `the recorded package name builds the authority and the address`() {
        EmbeddedArtSource.setSystemArtPackageName("com.stash.app.debug")
        assertThat(EmbeddedArtSource.systemArtAuthority).isEqualTo("com.stash.app.debug.embeddedart")
        assertThat(EmbeddedArtSource.systemArtUriFor(42L))
            .isEqualTo("content://com.stash.app.debug.embeddedart/art/42")
        // A blank name is ignored: the previous one stays in place.
        EmbeddedArtSource.setSystemArtPackageName("")
        assertThat(EmbeddedArtSource.systemArtAuthority).isEqualTo("com.stash.app.debug.embeddedart")
        EmbeddedArtSource.setSystemArtPackageName("com.stash.app")
        assertThat(EmbeddedArtSource.systemArtAuthority).isEqualTo("com.stash.app.embeddedart")
    }

    @Test
    fun `an embedded address is recognised and unwrapped`() {
        val address = EmbeddedArtSource.uriFor("/music/song.mp3")
        assertThat(EmbeddedArtSource.isEmbedded(address)).isTrue()
        assertThat(EmbeddedArtSource.audioPathOf(address)).isEqualTo("/music/song.mp3")
        assertThat(EmbeddedArtSource.isEmbedded("/files/downloaded_art/1.jpg")).isFalse()
        assertThat(EmbeddedArtSource.isEmbedded(null)).isFalse()
    }
}
