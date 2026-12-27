package cn.levanll.stoveside.update

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Inactive exact process update lease and actual structured worker drain.
 * No Context, View, URI, receipt, body, file or credentials held directly.
 * Worker binds exact Job for cancellation checkpoints until actual completion;
 * caller owns Handle and exact physical resource reference.
 * Retire before cancel; release only on actual registered completion and a
 * verified resource disposition. Unconfirmed cleanup quarantines this process.
 */
internal class OriginalUpdateProcessSession(
    private val requireMain: () -> Unit,
    private val postMain: (() -> Unit) -> Boolean,
) {
    internal class Ticket internal constructor()
    enum class Kind { Operation, Cleanup }
    enum class Disposition { NoEffect, PossibleResource, Retained, Cleared, Unconfirmed }
    enum class Completion { Completed, Cancelled, Failed, Unconfirmed }

    internal class Worker internal constructor(
        val ticket: Ticket,
        val kind: Kind,
        initial: Disposition,
        private val processQuarantined: AtomicBoolean,
        private val coordinator:OriginalUpdateProcessSession,
    ) {
        private val valid = AtomicBoolean(true)
        private val disposition = AtomicReference(initial)
        private val attachedJob = AtomicReference<Job?>(null)
        internal fun attachJob(job:Job) { check(attachedJob.compareAndSet(null,job)) }
        internal fun detachJob(job:Job) { check(attachedJob.compareAndSet(job,null)) }
        /** Cleanup may run after cancellation but only before exact physical Job completion. */
        internal fun isPhysicallyAttached(): Boolean = attachedJob.get() != null
        internal fun belongsTo(session:OriginalUpdateProcessSession):Boolean = coordinator===session

        /** Used only for normal effects; cleanup must not depend on a live UI. */
        fun checkpoint() {
            if (!valid.get() || processQuarantined.get() || attachedJob.get()?.isActive != true)
                throw CancellationException("Original update operation invalidated")
        }

        /** Call BEFORE any acquisition that may leave a physical resource. */
        fun beforePossibleResource() {
            check(kind==Kind.Operation) // cleanup cannot acquire a new resource
            checkpoint()
            while (true) {
                val old = disposition.get()
                if (old == Disposition.PossibleResource) return
                check(old == Disposition.NoEffect || old == Disposition.Cleared || old == Disposition.Retained)
                if (disposition.compareAndSet(old,Disposition.PossibleResource)) return
            }
        }

        /** Exact known resource remains owned by caller for later explicit action. */
        fun retained() = finish(Disposition.Retained)

        /** Only after exact physically verified cleanup (also after cancellation). */
        fun cleared() = finish(Disposition.Cleared)

        private fun finish(target: Disposition) {
            while (true) {
                val old = disposition.get()
                if (old == Disposition.Unconfirmed || processQuarantined.get()) return
                check(old == Disposition.PossibleResource)
                if (disposition.compareAndSet(old,target)) return
            }
        }

        /** Sticky before any later callback; never reset by a later close/success. */
        fun unconfirmed() {
            disposition.set(Disposition.Unconfirmed)
            processQuarantined.set(true)
            valid.set(false)
        }

        internal fun invalidate() { valid.set(false) }
        internal fun mayStart(): Boolean = valid.get() && !processQuarantined.get()
        internal fun disposition(): Disposition = disposition.get()
    }

    internal class Handle internal constructor(val worker: Worker, val job: Job) {
        /** Caller retires/invalidate exact worker first, then cancels only this job. */
        fun cancel() { worker.invalidate(); job.cancel() }
    }

    internal data class Drained(
        val worker: Worker,
        val completion: Completion,
        val retained: Boolean,
        val retired: Boolean,
        /** True only for this exact still-live root, never after retirement/quarantine. */
        val publish: Boolean,
    )

    private class Holder(val ticket: Ticket) {
        var retired = false
        var retained = false
        var worker: Worker? = null
    }
    private var holder: Holder? = null
    private val quarantined = AtomicBoolean(false)

    // Only this coordinator can issue a referential actual Main delivery.
    // Drained is a report, not authority: copies/forgeries are never accepted.
    private var cleanDelivery:Drained?=null

    /** One-use within the actual independent Main completion callback only.
     * No later replay, copied report, failed/cancelled/retained completion,
     * or quarantined process can release a storage/physical lease. */
    internal fun consumeCleanDrain(report:Drained,expected:Worker):Boolean {
        requireMain()
        if(cleanDelivery!==report || report.worker!==expected || expected.isPhysicallyAttached() ||
            report.completion!=Completion.Completed || report.retained || quarantined.get()) return false
        cleanDelivery=null
        return true
    }

    /** Main only. No new root on cancellation request or uncertain physical cleanup. */
    fun acquire(): Ticket? {
        requireMain()
        if (holder != null || quarantined.get()) return null
        return Ticket().also { holder = Holder(it) }
    }

    fun isLive(ticket: Ticket): Boolean {
        requireMain()
        val h = holder ?: return false
        return h.ticket === ticket && !h.retired && !quarantined.get()
    }

    fun isQuarantined(): Boolean = quarantined.get()

    /** Impossible/unbound physical uncertainty must still block this process. */
    internal fun quarantineUnbound() { quarantined.set(true) }

    /** Invalidate before caller cancels exact handle. Does not fake completion. */
    fun retire(ticket: Ticket): Worker? {
        requireMain()
        val h = holder ?: return null
        if (h.ticket !== ticket) return null
        h.retired = true
        val worker = h.worker
        if (worker?.kind == Kind.Operation) worker.invalidate()
        if (worker == null && !h.retained && !quarantined.get()) holder = null
        return worker
    }

    /**
     * Launch real structured LAZY worker. Attach token before actual Job start,
     * register invokeOnCompletion before start, post independently to Main.
     * Cleanup scope must be an independent caller-owned live scope, not a
     * disposed root scope. The block's exact cleanup belongs in its structured
     * finally. Caller does not store result/receipt in this coordinator.
     */
    fun launch(
        ticket: Ticket,
        kind: Kind,
        scope: CoroutineScope,
        block: suspend (Worker) -> Unit,
        onDrained: (Drained) -> Unit,
    ): Handle? {
        requireMain()
        val h = holder ?: return null
        if (h.ticket !== ticket || h.worker != null || quarantined.get() ||
            (kind == Kind.Operation && h.retired) ||
            (kind == Kind.Cleanup && !h.retained)) return null
        val worker = Worker(ticket,kind,
            if (h.retained) Disposition.PossibleResource else Disposition.NoEffect,quarantined,this)
        h.worker = worker
        var job: Job? = null
        try {
            val actual = scope.launch(start = CoroutineStart.LAZY) {
                if (kind == Kind.Operation) worker.checkpoint()
                block(worker)
            }
            job = actual
            worker.attachJob(actual) // exact actual Job before body can start
            actual.invokeOnCompletion { cause ->
                worker.detachJob(actual) // only actual completion; holder remains until Main
                // Handler is deliberately independent of the cancelled root scope.
                val result = when {
                    cause == null -> Completion.Completed
                    cause is CancellationException -> Completion.Cancelled
                    else -> Completion.Failed
                }
                // Do not carry raw Throwable/URL or resource into the Main queue.
                val posted = try {
                    postMain { complete(worker,result,onDrained) }
                } catch (t: Throwable) {
                    worker.unconfirmed()
                    if (t !is Exception || t is CancellationException) throw t
                    false
                }
                if (!posted) worker.unconfirmed()
            }
            // Already-cancelled parent may complete synchronously during hook
            // registration. Never start a stale worker or cancel a replacement.
            if (holder !== h || h.worker !== worker || !worker.mayStart()) {
                actual.cancel()
                return Handle(worker,actual)
            }
            if (!actual.start()) actual.cancel()
            return Handle(worker,actual)
        } catch (t: Throwable) {
            // No invented physical completion if hook registration/start failed.
            worker.unconfirmed()
            job?.cancel()
            throw t
        }
    }

    private fun complete(worker: Worker, result: Completion, callback: (Drained) -> Unit) {
        requireMain()
        val h = holder ?: return
        if (h.ticket !== worker.ticket || h.worker !== worker) return
        val state = worker.disposition()
        if (state == Disposition.PossibleResource || state == Disposition.Unconfirmed ||
            (worker.kind == Kind.Cleanup && state == Disposition.Retained)) worker.unconfirmed()
        val uncertain = quarantined.get()
        val completion = if (uncertain) Completion.Unconfirmed else result
        h.retained = state == Disposition.Retained || uncertain
        h.worker = null
        val publish = !h.retired && !uncertain && result != Completion.Cancelled && worker.mayStart()
        worker.invalidate()
        val report = Drained(worker,completion,h.retained,h.retired,publish)
        // Release exact old holder before callback; callback may be reentrant.
        if (h.retired && !h.retained && !uncertain) holder = null
        // Replace any previous delivery without making it replayable after a
        // reentrant completion. Only the exact callback's dynamic extent owns
        // this one-use clean witness, independent of publish/retired UI state.
        cleanDelivery=if(completion==Completion.Completed && !h.retained && !uncertain &&
            !worker.isPhysicallyAttached())report else null
        try { callback(report) }
        catch (t: Throwable) {
            // If publication/retired cleanup routing failed with retained exact
            // authority, leave the process conservatively held.
            if (report.retained) worker.unconfirmed()
            throw t
        } finally { if(cleanDelivery===report)cleanDelivery=null }
    }
}

/** Construct lazily on actual Main; no app initialization or UI wiring today. */
internal object AndroidOriginalUpdateProcess {
    val session: OriginalUpdateProcessSession by lazy {
        check(Looper.myLooper() === Looper.getMainLooper())
        val handler = Handler(Looper.getMainLooper())
        OriginalUpdateProcessSession(
            requireMain = { check(Looper.myLooper() === Looper.getMainLooper()) },
            postMain = { block -> handler.post { block() } },
        )
    }
}
