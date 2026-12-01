package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.projectTtsSpeakableEntry
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.state.CONVERSATION_WINDOW_MAX_ROWS
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TtsOpenChatReader
import dev.ipf.whitenoise.android.state.TtsOpenChatReaderHost
import dev.ipf.whitenoise.android.state.TtsOpenChatSpeechOwner
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.captureTtsAccountOwner
import dev.ipf.whitenoise.android.state.captureTtsAutoReadPolicy
import dev.ipf.whitenoise.android.state.conversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.parseMarkdownOrEmpty
import dev.ipf.whitenoise.android.ui.common.lifecycleOwner
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.Locale

/** Cancels native IO and only this mode's speech when the exact chat is no longer visible. */
@Suppress("FunctionNaming", "ComplexCondition") // Visibility, account, conversation and policy are independent gates.
@Composable
internal fun ConversationOpenChatReadAloudEffect(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    transcriptReady: Boolean,
) {
    val lifecycle = LocalContext.current.lifecycleOwner()?.lifecycle
    val policy by appState.ttsAutoReadPreferences.state.collectAsState()
    LaunchedEffect(appState, controller, transcriptReady, lifecycle, policy) {
        if (!transcriptReady || lifecycle == null) return@LaunchedEffect
        val account = controller.boundAccountRef ?: return@LaunchedEffect
        val group = controller.group.groupIdHex
        val accountCurrent = appState.captureTtsAccountOwner(account)
        val policyCurrent = appState.captureTtsAutoReadPolicy(group)
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow {
                // Read the observable visibility state as well as the call-time admission predicate.
                appState.conversationReadVisibility.value
                appState.isConversationDictationOriginVisible(account, group) &&
                    controller.acceptsConversationActionOwner(account, group) &&
                    accountCurrent() &&
                    policyCurrent()
            }.collectLatest { visible ->
                if (visible) {
                    runOpenChatReader(appState, controller) {
                        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            appState.isConversationDictationOriginVisible(account, group) &&
                            controller.acceptsConversationActionOwner(account, group) &&
                            accountCurrent() &&
                            policyCurrent()
                    }
                }
            }
        }
    }
}

/** The session id, not the global player, is the cancellation and microphone-pause ownership token. */
@Suppress("LongMethod", "CyclomaticComplexMethod") // Host and capture watcher share one lifecycle and cleanup owner.
private suspend fun runOpenChatReader(
    appState: WhiteNoiseAppState,
    conversation: ConversationController,
    current: () -> Boolean,
) = coroutineScope {
    val account = conversation.boundAccountRef ?: return@coroutineScope
    val group = conversation.group.groupIdHex
    val controller = appState.ttsController
    val microphone = appState.microphoneCaptureCoordinator.isHeld
    val owner = TtsOpenChatSpeechOwner(appState.readAloud, account, group)

    fun ready() =
        !microphone.value &&
            (
                controller.state.value is TtsState.Idle ||
                    (owner.ownsSpeech() && appState.ttsHistorySession.allowsLiveAppend(reconciledNativeWindow = true))
            )
    val host =
        object : TtsOpenChatReaderHost {
            override val controller = appState.ttsController

            override fun isCurrent() = current()

            override fun ownsSpeech() = owner.ownsSpeech()

            override fun isReady() = ready()

            override suspend fun awaitReady() {
                combine(
                    microphone,
                    controller.state,
                    appState.ttsHistorySession.edgeState,
                    appState.ttsHistorySession.conversationSource,
                ) { _, _, _, _ -> ready() }
                    .first { it }
            }

            override suspend fun open() =
                appState.conversationLiveSubscriptions().openTimeline(
                    account,
                    group,
                    CONVERSATION_WINDOW_MAX_ROWS,
                )

            override suspend fun project(record: TimelineMessageRecordFfi) =
                projectTtsSpeakableEntry(
                    message = TimelineProjector.toAppMessageRecord(record),
                    editedText = null,
                    senderDisplayName = appState.displayName(record.sender),
                    conversationMemberCount = conversation.memberCount.takeIf { conversation.membersLoaded },
                    parseMarkdown = { appState.parseMarkdownOrEmpty(it) },
                    mentionDisplayName = appState::mentionSpeechName,
                )

            override suspend fun authorize(currentSource: () -> Boolean): Boolean =
                appState.confirmTtsPlaybackTrust { current() && !microphone.value && currentSource() }

            override suspend fun start(
                entry: TtsSpeakableEntry,
                currentSource: () -> Boolean,
            ): Boolean {
                // speakAsync owns its preparation ticket. An external projection guard would
                // invalidate itself when that ticket is issued, rejecting every prepared start.
                val canCommit = { current() && !microphone.value && currentSource() }
                return appState
                    .speakAloudAutoRead(
                        group,
                        listOf(entry),
                        Locale.getDefault(),
                        backgroundPreparation = true,
                        canCommit = canCommit,
                    ).also { started ->
                        if (started) {
                            owner.ownsSpeech()
                            // Only this native-tail start is reconciled. Message-menu starts
                            // must prove tail attachment through the normal history pager.
                            appState.ttsHistorySession.onConversationSessionStarted(
                                account,
                                group,
                                reconciledNativeWindow = true,
                            )
                        }
                    }
            }

            override fun stopOwnedSpeech() = owner.stopOwnedSpeech()
        }
    val reader = TtsOpenChatReader(host)
    val captureWatcher =
        launch {
            owner.watchPlayback(microphone, reader.playbackAuthority, current)
        }
    try {
        reader.run()
    } finally {
        captureWatcher.cancel()
    }
}
