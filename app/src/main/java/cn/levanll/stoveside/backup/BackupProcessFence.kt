package cn.levanll.stoveside.backup

import cn.levanll.stoveside.backup.BackupImportAdmission.LiveState

/**
 * Inactive E2a referential process ledger. It does not observe Android,
 * Room, services, preferences, notifications or physical worker drain.
 * Future callers must prove those facts; no production call site.
 */
internal class BackupProcessFence {
    enum class Work { COOK_OR_RECIPE, PREFERENCE, STARTUP, SAFETY }
    enum class Service { TIMER, ALARM }
    enum class ServicePhase { PENDING, LIVE, STOPPING, UNKNOWN }
    enum class Cancel { DRAIN_REQUIRED, COMMIT_RESERVED, STALE }
    enum class Terminal { VERIFIED_TARGET, VERIFIED_PRIOR, UNKNOWN }
    class Epoch internal constructor()
    class WorkTicket internal constructor(val kind: Work)
    class ServiceTicket internal constructor(val kind: Service)
    class ImportOwner internal constructor()

    /** Point-in-time external observation, NOT proof supplied by this ledger. */
    data class RuntimeFacts(
        val cook: LiveState,
        val timer: LiveState,
        val alarm: LiveState,
        val notification: LiveState,
        val preview: LiveState,
        val pendingOsCallbacks: LiveState,
        val preferences: LiveState,
    ) {
        internal fun quiescent() = listOf(cook,timer,alarm,notification,preview,pendingOsCallbacks,preferences)
            .all { it == LiveState.QUIESCENT }
    }

    private data class Import(val owner: ImportOwner, var commit: Boolean = false,
                              var invalidated: Boolean = false)
    private var epoch = Epoch()
    private val work = LinkedHashSet<WorkTicket>()
    private val services = LinkedHashMap<ServiceTicket,ServicePhase>()
    private var replacing: Import? = null
    // An untrackable safety event cannot be suppressed by the ledger. Latch
    // unknown for the process instead; no reset pretending drain occurred.
    private var untrackedSafety = false

    private fun changed() { epoch = Epoch() }
    private fun room() = work.size + services.size < MAX_TRACKED
    private fun invalidateImport() { replacing?.invalidated = true }
    private fun idle() = work.isEmpty() && services.isEmpty() && !untrackedSafety
    private fun owned(owner: ImportOwner): Import? = replacing?.takeIf { it.owner === owner }

    /** Before launching any ordinary coroutine; null means reject, not queue. */
    @Synchronized fun beginOrdinary(kind: Work): WorkTicket? {
        if (kind == Work.SAFETY || replacing != null || !room()) return null
        return WorkTicket(kind).also { work.add(it); changed() }
    }

    /**
     * Safety never waits for an import. A null result means the caller must
     * still run its normal safety action, but imports remain unknown/held.
     */
    @Synchronized fun beginSafety(): WorkTicket? {
        invalidateImport()
        changed()
        if (!room()) { untrackedSafety = true; return null }
        return WorkTicket(Work.SAFETY).also { work.add(it) }
    }

    /** False/unknown drain retains the exact ticket, no generic reset. */
    @Synchronized fun finishWork(ticket: WorkTicket, physicallyDrained: Boolean): Boolean {
        if (ticket !in work) return false
        if (!physicallyDrained) { changed(); return false }
        work.remove(ticket)
        changed()
        return true
    }

    private fun newService(kind: Service, phase: ServicePhase): ServiceTicket? {
        invalidateImport()
        changed()
        if (!room()) { untrackedSafety = true; return null }
        return ServiceTicket(kind).also { services[it] = phase }
    }

    /** Register before calling Android startService/startForegroundService. */
    @Synchronized fun beginServiceRequest(kind: Service): ServiceTicket? = newService(kind,ServicePhase.PENDING)

    /** Cold/sticky/late callback without an exact admitted request is unknown. */
    @Synchronized fun unexpectedService(kind: Service): ServiceTicket? = newService(kind,ServicePhase.UNKNOWN)

    @Synchronized fun serviceStarted(ticket: ServiceTicket): Boolean {
        if (services[ticket] != ServicePhase.PENDING) return false
        services[ticket] = ServicePhase.LIVE
        changed()
        return true
    }

    /** Request failure is removable only if definitely never enqueued. */
    @Synchronized fun serviceRequestFailed(ticket: ServiceTicket, definitelyNotEnqueued: Boolean): Boolean {
        if (services[ticket] != ServicePhase.PENDING) return false
        if (definitelyNotEnqueued) services.remove(ticket)
        else services[ticket] = ServicePhase.UNKNOWN
        changed()
        return definitelyNotEnqueued
    }

    /** A stop request is NOT confirmation of worker or OS lifecycle drain. */
    @Synchronized fun serviceStopRequested(ticket: ServiceTicket): Boolean {
        val prior = services[ticket] ?: return false
        if (prior != ServicePhase.PENDING && prior != ServicePhase.LIVE) return false
        services[ticket] = ServicePhase.STOPPING
        changed()
        return true
    }

    /**
     * Each exact token must be drained by its actual lifecycle bridge.
     * Multiple admitted requests remain independently outstanding; a stale
     * callback cannot clear newer tokens. UNKNOWN requires actual proof too.
     */
    @Synchronized fun serviceDrained(ticket: ServiceTicket, physicallyDrained: Boolean): Boolean {
        if (!services.containsKey(ticket)) return false
        if (!physicallyDrained) {
            services[ticket] = ServicePhase.UNKNOWN
            changed()
            return false
        }
        services.remove(ticket)
        changed()
        return true
    }

    @Synchronized fun readEpoch(): Epoch? = if (replacing == null && work.isEmpty() && !untrackedSafety) epoch else null
    @Synchronized fun canPublishRead(observed: Epoch): Boolean =
        replacing == null && work.isEmpty() && !untrackedSafety && observed === epoch

    /** Actual cold/startup/OS state must be known by the caller; no default facts. */
    @Synchronized fun beginImport(observed: Epoch, facts: RuntimeFacts): ImportOwner? {
        if (replacing != null || !idle() || observed !== epoch || !facts.quiescent()) return null
        return ImportOwner().also { replacing = Import(it); changed() }
    }

    /** Fresh external observation ticket for this exclusive owner. */
    @Synchronized fun importEpoch(owner: ImportOwner): Epoch? {
        val op = owned(owner) ?: return null
        return if (!op.invalidated && idle()) epoch else null
    }

    /** Same exact lease while all observed external state remains quiescent. */
    @Synchronized fun importStillOwned(owner: ImportOwner, observed: Epoch, facts: RuntimeFacts): Boolean {
        val op = owned(owner) ?: return false
        if (!facts.quiescent()) {
            // A known active/unknown external observation invalidates this
            // exact owner permanently; do not wait for later idle and reuse.
            op.invalidated = true
            changed()
            return false
        }
        return !op.invalidated && idle() && observed === epoch
    }

    @Synchronized fun reserveCommit(owner: ImportOwner, observed: Epoch, facts: RuntimeFacts): Boolean {
        val op = owned(owner) ?: return false
        if (!importStillOwned(owner,observed,facts) || op.commit) return false
        op.commit = true
        // Preserve exact import observation epoch through the reserved body.
        return true
    }

    @Synchronized fun requestCancel(owner: ImportOwner): Cancel {
        val op = owned(owner) ?: return Cancel.STALE
        if (op.commit) return Cancel.COMMIT_RESERVED
        op.invalidated = true
        changed()
        return Cancel.DRAIN_REQUIRED
    }

    /** No precommit release until external reader/archive worker really drained. */
    @Synchronized fun finishPrecommit(owner: ImportOwner, physicallyDrained: Boolean): Boolean {
        val op = owned(owner) ?: return false
        if (op.commit) return false
        if (!physicallyDrained) { op.invalidated = true; changed(); return false }
        replacing = null
        changed()
        return true
    }

    /**
     * Trusted integration must also prove exact Stage B/E1 commit provenance
     * and language/final-state resolution. UNKNOWN or an unexpected safety
     * event after reserve remains held; never suppress actual alarm work.
     */
    @Synchronized fun finishCommit(owner: ImportOwner, observed: Epoch, facts: RuntimeFacts,
                                   terminal: Terminal, physicallyDrained: Boolean): Boolean {
        val op = owned(owner) ?: return false
        if (!op.commit) return false
        if (terminal == Terminal.UNKNOWN || !physicallyDrained ||
            !importStillOwned(owner,observed,facts)
        ) {
            op.invalidated = true
            changed()
            return false
        }
        replacing = null
        changed()
        return true
    }

    companion object { const val MAX_TRACKED = 256 }
}
