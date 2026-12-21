package io.github.mainactordev.speckit

/** One runtime event, as recorded in the journal. */
sealed interface RuntimeJournalEvent<out Intent, out Effect> {
    data class IntentReceived<out Intent>(val intent: Intent) : RuntimeJournalEvent<Intent, Nothing>
    data class StateCommitted(val epoch: Long) : RuntimeJournalEvent<Nothing, Nothing>
    data class OutputPublished(val count: Int) : RuntimeJournalEvent<Nothing, Nothing>
    data class EffectScheduled<out Effect>(val effect: Effect, val policy: EffectPolicy, val epoch: Long) :
        RuntimeJournalEvent<Nothing, Effect>
    data class EffectStarted<out Effect>(val effect: Effect, val epoch: Long) : RuntimeJournalEvent<Nothing, Effect>
    data class EffectCompleted<out Effect>(val effect: Effect, val epoch: Long) : RuntimeJournalEvent<Nothing, Effect>
    data class EffectCancelled<out Effect>(val effect: Effect) : RuntimeJournalEvent<Nothing, Effect>
    data class EffectDropped<out Effect>(val effect: Effect, val reason: PolicyDropReason) :
        RuntimeJournalEvent<Nothing, Effect>
    data class EffectFailed<out Effect>(val effect: Effect, val message: String) : RuntimeJournalEvent<Nothing, Effect>
}

data class RuntimeJournalEntry<out Intent, out Effect>(
    val timestampMillis: Long,
    val event: RuntimeJournalEvent<Intent, Effect>,
)

/** Bounded event log; the oldest entry is dropped when full. Not thread-safe: owned by one engine. */
class RuntimeJournal<Intent, Effect>(capacity: Int = 300) {
    private val capacity = maxOf(1, capacity)
    private val entries = ArrayDeque<RuntimeJournalEntry<Intent, Effect>>()

    fun append(event: RuntimeJournalEvent<Intent, Effect>) {
        if (entries.size == capacity) entries.removeFirst()
        entries.addLast(RuntimeJournalEntry(System.currentTimeMillis(), event))
    }

    fun snapshot(): List<RuntimeJournalEntry<Intent, Effect>> = entries.toList()
}
