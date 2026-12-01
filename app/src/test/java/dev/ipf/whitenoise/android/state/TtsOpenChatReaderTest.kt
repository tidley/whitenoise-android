package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.audio.tts.FakeSessionFocus
import dev.ipf.whitenoise.android.audio.tts.TtsController
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.projectTtsSpeakableEntry
import dev.ipf.whitenoise.android.core.TimelineProjector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class TtsOpenChatReaderTest {
    @Test
    fun explicitPauseResumeDuringProjectionRevalidatesWithoutRetiringTheCurrentSession() =
        runTest {
            val host = Host(page("old"))
            val job = backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            host.send(page("old", "one"))
            runCurrent()
            val session = host.controller.state.value.sessionId
            host.beforeProject = {
                host.beforeProject = null
                host.controller.pause()
                host.controller.resume()
            }
            host.send(page("old", "one", "two"))
            runCurrent()
            assertTrue(host.controller.state.value is TtsState.Speaking)
            assertEquals(session, host.controller.state.value.sessionId)
            assertEquals(listOf("one", "two"), host.controller.queuedMessageIds())
            assertEquals(3, host.engine.spoken.size)
            job.cancel()
        }

    @Test
    fun explicitStopDuringProjectionCannotResurrectThePendingArrival() =
        runTest {
            val host = Host(page("old"))
            val job = backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            host.send(page("old", "one"))
            runCurrent()
            host.beforeProject = { host.controller.stop() }
            host.send(page("old", "one", "two"))
            runCurrent()
            assertTrue(host.controller.state.value is TtsState.Idle)
            assertTrue(host.controller.queuedMessageIds().isEmpty())
            assertEquals(1, host.engine.spoken.size)
            job.cancel()
        }

    @Test
    fun sameChatManualHandoverDuringProjectionRebasesInsteadOfSplicingBeforeItsSelectedTail() =
        runTest {
            val host = Host(page("old"))
            val job = backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            host.beforeProject = {
                host.beforeProject = null
                assertTrue(host.controller.speak(listOf(entry("two"), entry("three")), Locale.US))
                host.ownedSession = host.controller.state.value.sessionId
            }
            host.send(page("old", "one", "two", "three", "four"))
            runCurrent()
            assertEquals(listOf("two", "three", "four"), host.controller.queuedMessageIds())
            assertEquals("Text two.", (host.controller.state.value as TtsState.Speaking).messagePreview)
            assertEquals(3, host.engine.spoken.size)
            job.cancel()
        }

    @Test
    fun detachedManualHistoryMustReachItsUnqueuedRemainderBeforeLiveArrivalCanAppend() =
        runTest {
            val host = Host(page("older", "middle", "old"))
            val job = backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            assertTrue(host.controller.speak(listOf(entry("older")), Locale.US))
            host.ownedSession = host.controller.state.value.sessionId
            host.ready.value = false
            host.send(page("older", "middle", "old", "new"))
            runCurrent()
            assertEquals(listOf("older"), host.controller.queuedMessageIds())
            assertTrue(host.controller.appendSpeech(entry("middle"), Locale.US))
            assertTrue(host.controller.appendSpeech(entry("old"), Locale.US))
            host.ready.value = true
            runCurrent()
            assertEquals(listOf("older", "middle", "old", "new"), host.controller.queuedMessageIds())
            job.cancel()
        }

    @Test
    fun anotherChatsSpeechIsNeitherExtendedNorStoppedByReaderCleanup() =
        runTest {
            val host = Host(page("old"))
            val job = backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            assertTrue(host.controller.speak(listOf(entry("other-chat")), Locale.US))
            host.ready.value = false
            val before = host.controller.state.value
            host.send(page("old", "new"))
            runCurrent()
            assertEquals(before, host.controller.state.value)
            assertEquals(listOf("other-chat"), host.controller.queuedMessageIds())
            job.cancel()
            runCurrent()
            assertEquals(before, host.controller.state.value)
        }

    @Test
    fun trimmedWindowRecoversItsAnchorAndPagesEveryInterveningArrivalInOrder() =
        runTest {
            val host = Host(page("old"))
            host.jump = page("old", "one").copy(hasMoreAfter = true)
            host.forward = page("one", "two")
            val job = backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            host.send(page("two"))
            runCurrent()
            assertEquals(listOf("old"), host.jumps)
            assertEquals(1, host.forwardCalls)
            assertEquals(listOf("one", "two"), host.controller.queuedMessageIds())
            job.cancel()
        }

    @Test
    fun fullPausedQueueFinishesBeforeAdmittingOverflowWithoutStoppingCurrentSpeech() =
        runTest {
            val host = Host(page("old"))
            val reader = TtsOpenChatReader(host, StandardTestDispatcher(testScheduler), maxRetainedMessages = 2)
            val job = backgroundScope.launch { reader.run() }
            runCurrent()
            host.send(page("old", "one"))
            runCurrent()
            host.controller.pause()
            val before = host.controller.state.value
            val generation = host.controller.playbackCallbackGeneration()
            host.send(page("old", "one", "two", "three"))
            runCurrent()
            assertTrue(host.controller.state.value is TtsState.Paused)
            assertEquals(listOf("one", "two"), host.controller.queuedMessageIds())
            assertEquals(before.sessionId, host.controller.state.value.sessionId)
            assertEquals(generation, host.controller.playbackCallbackGeneration())
            // Capacity must not withhold authority needed to resume a microphone-paused queue.
            assertTrue(reader.playbackAuthority.value)
            host.controller.resume()
            host.engine.complete(1)
            host.engine.complete(2)
            runCurrent()
            assertEquals(listOf("three"), host.controller.queuedMessageIds())
            assertEquals("Text three.", (host.controller.state.value as TtsState.Speaking).messagePreview)
            job.cancel()
        }

    @Test
    fun unrelatedArrivalPreservesManualEffectiveSourceButAnActualNativeEditRevokesIt() =
        runTest {
            val original = page("one").messages.single()
            val host = Host(page("one"))
            val selected =
                requireNotNull(
                    projectTtsSpeakableEntry(
                        TimelineProjector.toAppMessageRecord(original),
                        editedText = "Locally selected edit.",
                        senderDisplayName = "Alice",
                        parseMarkdown = { original.contentTokens },
                    ),
                )
            assertTrue(host.controller.speak(listOf(selected), Locale.US))
            host.ownedSession = host.controller.state.value.sessionId
            val before = host.controller.state.value
            val generation = host.controller.playbackCallbackGeneration()
            val job = backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            host.send(page("one", "two"))
            runCurrent()
            assertEquals(listOf("one", "two"), host.controller.queuedMessageIds())
            assertEquals(before.sessionId, host.controller.state.value.sessionId)
            assertEquals(generation, host.controller.playbackCallbackGeneration())
            host.send(page("one", "two").copy(messages = listOf(original.copy(plaintext = "Different native edit."))))
            runCurrent()
            assertTrue(host.controller.state.value is TtsState.Idle)
            job.cancel()
        }

    @Test
    fun arrivalPreservesCurrentSessionCallbackAndProgressUntilCurrentMessageFinishes() =
        runTest {
            val host = Host(page("old"))
            val job = backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            host.send(page("old", "one"))
            runCurrent()
            val before = host.controller.state.value as TtsState.Speaking
            val generation = host.controller.playbackCallbackGeneration()
            val first = host.engine.spoken.first()
            host.send(page("old", "one", "two"))
            runCurrent()
            val after = host.controller.state.value as TtsState.Speaking
            assertEquals(before.sessionId, after.sessionId)
            assertEquals(before.messageProgressGeneration, after.messageProgressGeneration)
            assertEquals(before.messagePreview, after.messagePreview)
            assertEquals(generation, host.controller.playbackCallbackGeneration())
            assertSame(first, host.engine.spoken.first())
            host.engine.complete(0)
            assertEquals("Text two.", (host.controller.state.value as TtsState.Speaking).messagePreview)
            job.cancel()
        }

    @Test
    fun pausedManualSameChatQueueIsExtendedWithoutDuplicateFailureOrReplay() =
        runTest {
            val host = Host(page("old"))
            val job = backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            assertTrue(host.controller.speak(listOf(entry("one"), entry("two")), Locale.US))
            host.ownedSession = host.controller.state.value.sessionId
            host.controller.pause()
            val before = host.controller.state.value
            val generation = host.controller.playbackCallbackGeneration()
            host.send(page("old", "one", "two", "three"))
            runCurrent()
            assertTrue(host.controller.state.value is TtsState.Paused)
            assertEquals(listOf("one", "two", "three"), host.controller.queuedMessageIds())
            assertEquals(before.sessionId, host.controller.state.value.sessionId)
            assertEquals(generation, host.controller.playbackCallbackGeneration())
            assertEquals(2, host.engine.spoken.size)
            job.cancel()
        }

    @Test
    fun unreadInitialWindowReturnsToLatestBeforeEstablishingTheSilentBaseline() =
        runTest {
            val host = Host(page("unread").copy(hasMoreAfter = true))
            host.latest = page("old", "latest")
            val job = backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            assertEquals(1, host.latestCalls)
            assertTrue(host.engine.spoken.isEmpty())
            host.send(page("old", "latest", "new"))
            runCurrent()
            assertEquals(listOf("new"), host.controller.queuedMessageIds())
            job.cancel()
        }

    @Test
    fun deletionWhileConsentIsOpenNeverSpeaksTheCapturedBody() =
        runTest {
            val host = Host(page("old"))
            val approval = CompletableDeferred<Unit>()
            host.beforeAuthorize = { approval.await() }
            val job = backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            host.send(page("old", "new"))
            runCurrent()
            val deleted =
                page("old", "new").let {
                    it.copy(
                        messages =
                            it.messages.map { row ->
                                if (row.messageIdHex == "new") row.copy(deleted = true) else row
                            },
                    )
                }
            host.send(deleted)
            runCurrent()
            approval.complete(Unit)
            runCurrent()
            assertTrue(host.engine.spoken.isEmpty())
            job.cancel()
        }

    @Test
    fun closureDuringMicrophoneDeferralRetiresRetainedSpeech() =
        runTest {
            val host = Host(page("old"))
            backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            host.send(page("old", "one"))
            runCurrent()
            host.controller.pause()
            host.ready.value = false
            host.send(page("old", "one", "two"))
            runCurrent()
            host.windows.close()
            runCurrent()
            assertTrue(host.controller.state.value is TtsState.Idle)
            assertEquals(1, host.closes)
        }

    @Test
    fun delayedInitialSnapshotEstablishesASilentBaseline() =
        runTest {
            val host = Host(page("old"))
            host.snapshotReady = false
            val job = backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            host.snapshotReady = true
            host.send(page("old"))
            runCurrent()
            assertTrue(host.engine.spoken.isEmpty())
            host.send(page("old", "new"))
            runCurrent()
            assertEquals(listOf("new"), host.controller.queuedMessageIds())
            job.cancel()
        }

    @Test
    fun newArrivalRestartsAnIdleReaderWithoutReplayingCompletedSpeech() =
        runTest {
            val host = Host(page("old"))
            val job = backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            host.send(page("old", "one"))
            runCurrent()
            host.engine.complete(0)
            runCurrent()
            assertTrue(host.controller.state.value is TtsState.Idle)
            host.send(page("old", "one", "two"))
            runCurrent()
            assertEquals(listOf("two"), host.controller.queuedMessageIds())
            job.cancel()
        }

    @Test
    fun feedClosureRetiresOwnedSpeech() =
        runTest {
            val host = Host(page("old"))
            backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            host.send(page("old", "one"))
            runCurrent()
            host.windows.close()
            runCurrent()
            assertTrue(host.controller.state.value is TtsState.Idle)
            assertEquals(1, host.closes)
        }

    @Test
    fun baselineIsSilentAndCompleteIncomingBatchesAreReadOnce() =
        runTest {
            val host = Host(page("old"))
            val job = backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            assertTrue(host.engine.spoken.isEmpty())
            host.send(page("old", "one", "two"))
            runCurrent()
            host.send(page("old", "one", "two"))
            runCurrent()
            assertEquals(listOf("one", "two"), host.controller.queuedMessageIds())
            job.cancel()
            runCurrent()
            assertTrue(host.controller.state.value is TtsState.Idle)
            assertEquals(1, host.closes)
        }

    @Test
    fun outgoingRowsAreConsumedWithoutBeingRead() =
        runTest {
            val host = Host(page("old"))
            val job = backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            val sent = timelineRecord("sent", 1uL, "My message").copy(direction = "sent")
            host.send(TimelinePageFfi(page("old").messages + sent + page("new").messages, false, false))
            runCurrent()
            assertEquals(listOf("new"), host.controller.queuedMessageIds())
            job.cancel()
        }

    @Test
    fun microphoneDeferralRevalidatesTextBeforeStarting() =
        runTest {
            val host = Host(page("old"))
            val job = backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            host.ready.value = false
            host.send(page("old", "new"))
            runCurrent()
            assertTrue(host.engine.spoken.isEmpty())
            host.current = TimelinePageFfi(page("old").messages + timelineRecord("new", 1uL, "Edited."), false, false)
            host.ready.value = true
            runCurrent()
            assertEquals(listOf("Alice: Edited."), host.engine.spoken.map { it.text })
            job.cancel()
        }

    @Test
    fun cancelledPreparationCannotStartOrStopReplacementSpeech() =
        runTest {
            val host = Host(page("old"))
            val job = backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            host.beforeProject = {
                host.currentOwner = false
                host.ownedSession = null
                host.controller.speak(listOf(entry("manual")), Locale.US)
            }
            host.send(page("old", "new"))
            runCurrent()
            assertEquals(listOf("manual"), host.controller.queuedMessageIds())
            job.cancel()
            runCurrent()
            assertEquals(listOf("manual"), host.controller.queuedMessageIds())
        }

    @Test
    fun missingAnchorAndFeedClosureFailClosed() =
        runTest {
            val host = Host(page("old"))
            backgroundScope.launch { TtsOpenChatReader(host, StandardTestDispatcher(testScheduler)).run() }
            runCurrent()
            host.send(page("old", "new"))
            runCurrent()
            host.send(page("disjoint"))
            runCurrent()
            assertTrue(host.controller.state.value is TtsState.Idle)
            assertEquals(1, host.closes)
        }

    private class Host(
        var current: TimelinePageFfi,
    ) : TtsOpenChatReaderHost {
        val engine = FakeSessionEngine()
        override val controller = TtsController(FakeSessionFocus(), maxChunkLength = 4_000)
        val windows = Channel<TimelinePageFfi>(Channel.UNLIMITED)
        val ready = MutableStateFlow(true)
        var currentOwner = true
        var ownedSession: Long? = null
        var closes = 0
        var snapshotReady = true
        var latest: TimelinePageFfi? = null
        var latestCalls = 0
        var jump: TimelinePageFfi? = null
        var forward: TimelinePageFfi? = null
        var forwardCalls = 0
        val jumps = mutableListOf<String>()
        var beforeProject: (() -> Unit)? = null
        var beforeAuthorize: (suspend () -> Unit)? = null

        init {
            controller.attachEngine(engine)
        }

        suspend fun send(page: TimelinePageFfi) {
            current = page
            windows.send(page)
        }

        override fun isCurrent() = currentOwner

        override fun ownsSpeech() = ownedSession == controller.state.value.sessionId

        override fun isReady() = ready.value

        override suspend fun awaitReady() {
            ready.first { it }
        }

        override fun stopOwnedSpeech() {
            if (ownsSpeech()) controller.stop()
            ownedSession = null
        }

        override suspend fun authorize(currentSource: () -> Boolean): Boolean {
            beforeAuthorize?.invoke()
            return currentSource()
        }

        override suspend fun start(
            entry: TtsSpeakableEntry,
            currentSource: () -> Boolean,
        ): Boolean {
            if (!isCurrent() || !isReady() || !currentSource()) return false
            return controller.speak(listOf(entry), Locale.US).also {
                if (it) ownedSession = controller.state.value.sessionId
            }
        }

        override suspend fun project(record: TimelineMessageRecordFfi): TtsSpeakableEntry? {
            beforeProject?.invoke()
            return entry(record.messageIdHex).copy(text = record.plaintext, sourceText = record.plaintext)
        }

        override suspend fun open() =
            object : ConversationTimelineSubscriptionHandle {
                override fun snapshot() = current.takeIf { snapshotReady }

                override suspend fun nextWindow() = windows.receiveCatching().getOrNull()

                override suspend fun paginateBackwards(count: UInt) = unchanged()

                override suspend fun paginateForwards(count: UInt): TimelinePageOutcome {
                    forwardCalls++
                    return forward?.let {
                        current = it
                        TimelinePageOutcome.Advanced(it)
                    } ?: unchanged()
                }

                override suspend fun jumpToMessage(messageIdHex: String): ConversationJumpOutcome {
                    jumps += messageIdHex
                    return jump?.let {
                        current = it
                        ConversationJumpOutcome.Window(TimelinePageOutcome.Advanced(it))
                    }
                        ?: ConversationJumpOutcome.Missing
                }

                override suspend fun returnToLatest(): TimelinePageFfi? {
                    latestCalls++
                    return latest?.also { current = it }
                }

                override fun close() {
                    closes++
                }

                private fun unchanged() =
                    TimelinePageOutcome.Unchanged(
                        reason = ConversationWindowUnchangedReason.TERMINAL,
                        current = current,
                    )
            }
    }

    companion object {
        private fun entry(id: String) = TtsSpeakableEntry("alice", "Alice", "Text $id.", messageIdHex = id)

        private fun page(vararg ids: String) =
            TimelinePageFfi(
                ids.mapIndexed { index, id ->
                    timelineRecord(id, index.toULong(), "Text $id.").copy(direction = "received")
                },
                false,
                false,
            )
    }
}
