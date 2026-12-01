package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.audio.tts.TtsController
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.util.Locale

/** Platform/lifecycle inputs; the reader keeps only a native cursor, never a second message store. */
internal interface TtsOpenChatReaderHost {
    val controller: TtsController

    fun isCurrent(): Boolean

    fun ownsSpeech(): Boolean

    fun isReady(): Boolean

    suspend fun awaitReady()

    suspend fun open(): ConversationTimelineSubscriptionHandle

    suspend fun project(record: TimelineMessageRecordFfi): TtsSpeakableEntry?

    suspend fun authorize(currentSource: () -> Boolean): Boolean

    suspend fun start(
        entry: TtsSpeakableEntry,
        currentSource: () -> Boolean,
    ): Boolean

    fun stopOwnedSpeech()
}

/** A visible-chat-only native reader. Native ordering and paging also cover a screen scrolled into history. */
internal class TtsOpenChatReader(
    private val host: TtsOpenChatReaderHost,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val maxRetainedMessages: Int = CONVERSATION_WINDOW_MAX_ROWS.toInt(),
    private val maxRetainedTextChars: Int = 1_048_576,
) {
    private var tail: String? = null
    private var session: Long? = null
    private val sourceGuard = TtsQueuedSourceGuard()
    private var capacityDeferred = false
    private var next: Deferred<TimelinePageFfi?>? = null
    private val authority = MutableStateFlow(false)

    /** A known native replacement revokes automatic Resume until that replacement is reconciled. */
    val playbackAuthority = authority.asStateFlow()

    // Native open, receive and teardown share one cancellation/cleanup boundary.
    @Suppress("TooGenericExceptionCaught", "CyclomaticComplexMethod")
    suspend fun run(): Unit =
        coroutineScope {
            var subscription: ConversationTimelineSubscriptionHandle? = null
            try {
                // Adopt even a handle whose native open outlived cancellation, then close it in finally.
                val active = withContext(NonCancellable) { host.open() }
                subscription = active
                currentCoroutineContext().ensureActive()
                val opened = withContext(io) { active.snapshot() ?: active.nextWindow() } ?: return@coroutineScope
                // AUTOMATIC opens may anchor at unread history. LIVE ignores that backlog, but
                // must still subscribe at the native tail rather than silently disabling itself.
                val initial =
                    if (opened.hasMoreAfter) {
                        withContext(io) { active.returnToLatest() } ?: currentPage(active)
                    } else {
                        opened
                    } ?: return@coroutineScope
                if (initial.hasMoreAfter) return@coroutineScope
                tail = initial.messages.lastOrNull()?.messageIdHex
                next = nextWindow(active, this)
                authority.value = next?.isCompleted == false
                while (host.isCurrent()) {
                    val page = takeNext(active, this) ?: return@coroutineScope
                    if (!consume(active, page, this)) return@coroutineScope
                    authority.value = next?.isCompleted == false
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Fail closed; reopening the chat explicitly establishes a new baseline.
            } finally {
                host.stopOwnedSpeech()
                authority.value = false
                withContext(NonCancellable) {
                    try {
                        withContext(io) { subscription?.cancel() }
                    } catch (_: Exception) {
                        // Continue releasing the reader even when native cancellation fails.
                    } finally {
                        next?.cancelAndJoin()
                        withContext(io) {
                            try {
                                subscription?.close()
                            } catch (_: Exception) {
                                // Speech is retired; cleanup must not crash the UI or stop a new owner.
                            }
                        }
                    }
                }
            }
        }

    // Keep native order, suspension revalidation and cursor advancement in one admission loop.
    @Suppress("CyclomaticComplexMethod", "ReturnCount", "LoopWithTooManyJumpStatements")
    private suspend fun consume(
        active: ConversationTimelineSubscriptionHandle,
        update: TimelinePageFfi,
        scope: CoroutineScope,
    ): Boolean {
        adoptSpeechTail()
        var page = reconcile(active, update) ?: return false
        while (host.isCurrent()) {
            revokeChangedSpeech(page)
            val following = following(page) ?: return false
            var retry = false
            for (record in following) {
                currentCoroutineContext().ensureActive()
                if (!host.isCurrent()) return false
                if (!host.isReady()) {
                    if (!awaitReady(active, scope)) return false
                    // Revalidate retained input after the wait before using its plaintext,
                    // including when no further update arrives.
                    val fresh = currentPage(active) ?: return false
                    adoptSpeechTail()
                    page = reconcile(active, fresh) ?: return false
                    retry = true
                    break
                }
                if (!accept(record, active)) {
                    if (adoptSpeechTail()) {
                        page = reconcile(active, currentPage(active) ?: return false) ?: return false
                        retry = true
                        break
                    }
                    if (next?.isCompleted == true) {
                        val fresh = takeNext(active, scope) ?: return false
                        page = reconcile(active, fresh) ?: return false
                        retry = true
                        break
                    }
                    if (!host.isCurrent() || (host.isReady() && !capacityDeferred)) return false
                    // Capture or another playback may have taken ownership during projection.
                    // Capacity waits still have a reconciled source: do not strand a queue
                    // paused by capture by withholding the authority required to resume it.
                    if (capacityDeferred) authority.value = next?.isCompleted == false
                    if (!awaitReady(active, scope, capacityDeferred)) return false
                    val fresh = currentPage(active) ?: return false
                    adoptSpeechTail()
                    page = reconcile(active, fresh) ?: return false
                    retry = true
                    break
                }
                tail = record.messageIdHex
            }
            if (retry) continue
            if (!page.hasMoreAfter) return true
            val next = withContext(io) { active.paginateForwards(CONVERSATION_WINDOW_MAX_ROWS) }
            page = (next as? TimelinePageOutcome.Advanced)?.page ?: return false
            if (following(page).isNullOrEmpty()) return false
        }
        return false
    }

    private fun following(page: TimelinePageFfi): List<TimelineMessageRecordFfi>? {
        val anchor = tail ?: return page.messages
        val index = page.messages.indexOfFirst { it.messageIdHex == anchor }
        return if (index < 0) null else page.messages.drop(index + 1)
    }

    /** A same-chat Speak selection replaces the audible window, not the reader. Continue from
     * its accepted queue tail, never from a row omitted by a capped/manual history selection.
     */
    private fun adoptSpeechTail(): Boolean {
        val state = host.controller.state.value
        val adoptable = host.isReady() && host.ownsSpeech()
        if (!adoptable || state is TtsState.Idle || state.sessionId == session) return false
        host.controller
            .queuedMessageIds()
            .lastOrNull()
            ?.let { tail = it }
        session = state.sessionId
        return true
    }

    private suspend fun reconcile(
        active: ConversationTimelineSubscriptionHandle,
        page: TimelinePageFfi,
    ): TimelinePageFfi? {
        if (following(page) != null) return page
        val jump = withContext(io) { active.jumpToMessage(requireNotNull(tail)) }
        return ((jump as? ConversationJumpOutcome.Window)?.outcome as? TimelinePageOutcome.Advanced)
            ?.page
            ?.takeIf { following(it) != null }
    }

    // Admission guards must all hold before projecting private text or extending the audible queue.
    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    private suspend fun accept(
        record: TimelineMessageRecordFfi,
        active: ConversationTimelineSubscriptionHandle,
    ): Boolean {
        capacityDeferred = false
        if (record.direction != "received" || record.deleted || record.invalidationStatus != null) return true
        // History or a manual same-chat selection may already have queued this native row.
        // appendSpeech returns false for duplicates; that is not feed loss or overflow.
        if (host.ownsSpeech() && record.messageIdHex in host.controller.queuedMessageIds()) return true
        if (record.plaintext.length > maxRetainedTextChars) return false
        val preparingSession = host.controller.state.value.sessionId
        val projectionCurrent = host.controller.speechStartProjectionGuard()
        val pending = next ?: return false
        val currentSource = { next === pending && !pending.isCompleted }
        if (!host.authorize(currentSource)) return false
        // Consent can suspend. Resolve the accepted native body again, never the text captured
        // before the prompt. A concurrently completed replacement revokes the preparation below.
        val fresh = currentPage(active) ?: return false
        val accepted = fresh.messages.firstOrNull { it.messageIdHex == record.messageIdHex } ?: return false
        if (accepted.deleted || accepted.invalidationStatus != null) return true
        val entry = withContext(io) { host.project(accepted) } ?: return true
        if (maxOf(entry.text.length, entry.sourceText?.length ?: 0) > maxRetainedTextChars) return false
        val sameSession = host.controller.state.value.sessionId == preparingSession
        val ownsPreparation = sameSession && projectionCurrent()
        if (!ownsPreparation) {
            // An explicit transport action may have kept the session but replaced its
            // audible window. Rebase active same-chat speech; never revive an explicit Stop.
            session = null
            return false
        }
        if (!host.isCurrent() || !host.isReady()) return false
        val state = host.controller.state.value
        return if (state is TtsState.Idle) {
            host.start(entry, currentSource)
        } else {
            // A full audible window drains before admission resumes. Keep the native anchor,
            // not extra plaintext, and never interrupt the current message for an arrival.
            val queued = host.controller.queuedMessagesSnapshot()
            capacityDeferred =
                queued.size >= maxRetainedMessages ||
                queued.sumOf { message ->
                    message.presentationEntry?.let { maxOf(it.text.length, it.sourceText?.length ?: 0).toLong() }
                        ?: message.chunks.sumOf { it.text.length.toLong() }
                } + maxOf(entry.text.length, entry.sourceText?.length ?: 0) > maxRetainedTextChars
            currentSource() &&
                host.ownsSpeech() &&
                !capacityDeferred &&
                host.controller.appendSpeech(entry, Locale.getDefault())
        }
    }

    private suspend fun takeNext(
        active: ConversationTimelineSubscriptionHandle,
        scope: CoroutineScope,
    ): TimelinePageFfi? {
        val page = next?.await() ?: return null
        next = nextWindow(active, scope)
        return page
    }

    /** Window snapshots install revisions once. Never steal the receive loop's next revision by
     * calling snapshot again; use its authoritative retained replacement. Legacy streams have no
     * installed-window sidecar and continue to expose a non-consuming current snapshot instead.
     */
    private suspend fun currentPage(active: ConversationTimelineSubscriptionHandle): TimelinePageFfi? =
        active.latestInstalledWindow()?.page ?: withContext(io) { active.snapshot() }

    private fun nextWindow(
        active: ConversationTimelineSubscriptionHandle,
        scope: CoroutineScope,
    ) = scope.async(io) {
        try {
            active.nextWindow()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        } finally {
            authority.value = false
        }
    }

    /** Feed loss and revocation remain authoritative while capture or manual playback blocks admission. */
    private suspend fun awaitReady(
        active: ConversationTimelineSubscriptionHandle,
        scope: CoroutineScope,
        awaitCapacity: Boolean = false,
    ): Boolean =
        coroutineScope {
            fun readyForAppend() = host.isReady() && (!awaitCapacity || host.controller.state.value is TtsState.Idle)

            val readiness =
                async {
                    if (awaitCapacity) host.controller.state.first { it is TtsState.Idle }
                    host.awaitReady()
                }
            try {
                while (!readyForAppend() && host.isCurrent()) {
                    val pending = next ?: return@coroutineScope false
                    val ready =
                        select {
                            pending.onAwait { page ->
                                if (page == null) return@onAwait false
                                revokeChangedSpeech(page)
                                next = nextWindow(active, scope)
                                if (awaitCapacity) authority.value = next?.isCompleted == false
                                false
                            }
                            readiness.onAwait { true }
                        }
                    if (!ready && pending.isCompleted && pending.await() == null) return@coroutineScope false
                }
                host.isCurrent()
            } finally {
                readiness.cancelAndJoin()
            }
        }

    private fun revokeChangedSpeech(page: TimelinePageFfi) {
        if (!host.ownsSpeech()) return
        if (sourceGuard.invalidates(host.controller, page)) {
            host.stopOwnedSpeech()
        }
    }
}
