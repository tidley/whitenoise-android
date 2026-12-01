package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.audio.tts.TtsController
import dev.ipf.whitenoise.android.audio.tts.ttsSourceFingerprint

/** Bounded source identities for the current audible queue, not a second message store. */
internal class TtsQueuedSourceGuard {
    private var session: Long? = null
    private val observed = mutableMapOf<String, String>()

    fun invalidates(
        controller: TtsController,
        page: TimelinePageFfi,
    ): Boolean {
        if (session != controller.state.value.sessionId) {
            observed.clear()
            session = controller.state.value.sessionId
        }
        val queued = controller.queuedMessagesSnapshot().associateBy { it.messageIdHex }
        observed.keys.retainAll(queued.keys)
        return page.messages.any { row ->
            val captured = queued[row.messageIdHex] ?: return@any false
            if (row.deleted || row.invalidationStatus != null) return@any true
            val entry = captured.presentationEntry ?: return@any false
            val source = entry.sourceText ?: return@any false
            val current = ttsSourceFingerprint(row.plaintext)
            val previous =
                observed.put(row.messageIdHex, current)
                    ?: entry.nativeSourceFingerprint ?: ttsSourceFingerprint(source)
            // A local effective edit can differ from unchanged native plaintext. Only a
            // native body change revokes it; catching up to the selected body is harmless.
            previous != current && source != row.plaintext
        }
    }
}
