package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.audio.tts.FakeSessionFocus
import dev.ipf.whitenoise.android.audio.tts.TtsController
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.ttsSourceFingerprint
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class TtsQueuedSourceGuardTest {
    @Test
    fun nativeCatchupToTheSelectedEditIsHarmlessButRevertingAfterCatchupRevokes() {
        val player = player()
        val selected = entry("Local effective edit.", nativeBody = "Original native body.")
        assertTrue(player.speak(listOf(selected), Locale.US))
        val guard = TtsQueuedSourceGuard()
        assertFalse(guard.invalidates(player, page("Original native body.")))
        assertFalse(guard.invalidates(player, page("Local effective edit.")))
        assertTrue(guard.invalidates(player, page("Original native body.")))
        player.stop()
    }

    @Test
    fun sourceIdentityIsResetOnSessionReplacementAndDeletionAlwaysRevokes() {
        val player = player()
        val guard = TtsQueuedSourceGuard()
        assertTrue(player.speak(listOf(entry("First body.")), Locale.US))
        assertFalse(guard.invalidates(player, page("First body.")))
        assertTrue(player.speak(listOf(entry("Selected edit.", nativeBody = "New native baseline.")), Locale.US))
        assertFalse(guard.invalidates(player, page("New native baseline.")))
        val deleted =
            page("New native baseline.").let { it.copy(messages = it.messages.map { row -> row.copy(deleted = true) }) }
        assertTrue(guard.invalidates(player, deleted))
        player.stop()
    }

    @Test
    fun entriesWithoutANativeFingerprintStillRevokeOnAnAuthoritativeBodyMismatch() {
        val player = player()
        assertTrue(player.speak(listOf(entry("Captured.").copy(nativeSourceFingerprint = null)), Locale.US))
        assertTrue(TtsQueuedSourceGuard().invalidates(player, page("Changed.")))
        player.stop()
    }

    private fun player() =
        TtsController(FakeSessionFocus(), maxChunkLength = 4_000).also {
            it.attachEngine(FakeSessionEngine())
        }

    private fun entry(
        body: String,
        nativeBody: String = body,
    ) = TtsSpeakableEntry(
        "sender",
        "Sender",
        body,
        messageIdHex = "m1",
        sourceText = body,
        nativeSourceFingerprint = ttsSourceFingerprint(nativeBody),
    )

    private fun page(body: String) = TimelinePageFfi(listOf(timelineRecord("m1", 0uL, body)), false, false)
}
