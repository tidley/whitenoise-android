package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.tts.TtsState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine

/** Same-chat manual selections hand over to LIVE; cleanup may only stop a session it adopted. */
internal class TtsOpenChatSpeechOwner(
    private val readAloud: AppReadAloud,
    private val account: String,
    private val group: String,
) {
    var sessionId: Long? = null
        private set

    fun ownsSpeech(): Boolean {
        val committedSession =
            readAloud.ttsHistorySession.conversationSource.value
                ?.sessionId
        val owned =
            committedSession == readAloud.ttsController.state.value.sessionId &&
                readAloud.ttsSpeechAccountRef == account &&
                readAloud.ownsTtsAutoReadSession(group)
        if (owned) sessionId = readAloud.ttsController.state.value.sessionId
        return owned
    }

    /** Ownership and capture follow playback starts, even when the native timeline stays silent. */
    suspend fun watchPlayback(
        microphone: StateFlow<Boolean>,
        authority: StateFlow<Boolean>,
        current: () -> Boolean,
    ) {
        val controller = readAloud.ttsController
        var pausedSession: Long? = null
        var pausedGeneration: Long? = null
        combine(
            microphone,
            authority,
            controller.state,
            readAloud.ttsHistorySession.conversationSource,
        ) { held, authoritative, _, _ -> held to authoritative }
            .collect { (held, authoritative) ->
                if (!current()) return@collect
                // Playback state can precede the start's ownership assignment. The source
                // signal also wakes this collector after the account/chat key is installed.
                val owned = ownsSpeech()
                if (held && owned && controller.state.value is TtsState.Speaking) {
                    controller.pause()
                    pausedSession = sessionId
                    pausedGeneration = controller.playbackCallbackGeneration()
                } else if (!held && authoritative) {
                    val samePause =
                        sessionId == pausedSession &&
                            controller.playbackCallbackGeneration() == pausedGeneration
                    if (owned && samePause) controller.resume()
                    pausedSession = null
                    pausedGeneration = null
                }
            }
    }

    fun stopOwnedSpeech() {
        // Do not consult active-account ownership here: switching accounts must also
        // retire the old private queue. The session token protects replacement speech.
        if (sessionId != null &&
            sessionId == readAloud.ttsController.state.value.sessionId &&
            readAloud.ttsSpeechAccountRef == account
        ) {
            readAloud.stopSpeaking()
        }
        sessionId = null
    }
}
