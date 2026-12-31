package cn.levanll.stoveside.update

import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Original updater C1: pure eligibility and exact reference owner model.
 * No trusted production pin is embedded. No PM, file, network, installer or caller wiring.
 */
internal class OriginalSignerSet private constructor(private val canonical: List<String>) {
    override fun equals(other: Any?): Boolean = other is OriginalSignerSet && canonical == other.canonical
    override fun hashCode(): Int = canonical.hashCode()

    companion object {
        private const val MAX_SIGNERS = 8
        private val digest = Regex("[0-9a-f]{64}")

        /** Bounded, exact duplicate-free current signer witness, not certificate provenance. */
        fun capture(input: List<*>?): OriginalSignerSet? {
            if (input == null) return null
            return try {
                val count = input.size
                if (count !in 1..MAX_SIGNERS) return null
                val iterator = input.iterator()
                val result = ArrayList<String>(count)
                val unique = HashSet<String>(count)
                repeat(count) {
                    if (!iterator.hasNext()) return null
                    val item = iterator.next() as? String ?: return null
                    if (!digest.matches(item) || !unique.add(item)) return null
                    result.add(item)
                }
                if (iterator.hasNext() || input.size != count) return null
                result.sort()
                OriginalSignerSet(Collections.unmodifiableList(result))
            } catch (e: CancellationException) {
                throw e
            } catch (_: RuntimeException) {
                null
            }
        }
    }
}

/** Trusted caller assertion only. Future adapter must independently establish original pin provenance. */
internal class OriginalSignerPin private constructor(internal val fullCurrent: OriginalSignerSet) {
    companion object {
        fun fromTrustedEvidence(signers: List<*>?): OriginalSignerPin? =
            OriginalSignerSet.capture(signers)?.let { OriginalSignerPin(it) }
    }
}

internal data class OriginalInstalledEvidence(
    val packageName: String?,
    val versionName: String?,
    val versionCode: Long?,
    val currentSigners: OriginalSignerSet?,
)

internal data class OriginalArchiveEvidence(
    val packageName: String?,
    val versionName: String?,
    val versionCode: Long?,
    val currentSigners: OriginalSignerSet?,
    val monolithic: Boolean?,
    /** Trusted adapter must bind full APK signature verification to the exact hashed closed bytes. */
    val signatureVerified: Boolean?,
)

/** Opaque reference only; future file adapter must prove the same newly owned actual file. */
internal class OriginalFileToken internal constructor() {
    private val stageClaimed = AtomicBoolean(false)
    /** One exclusive C2 staging attempt across all stage instances for this token. */
    internal fun claimStage(): Boolean = stageClaimed.compareAndSet(false, true)
}

internal data class OriginalFileEvidence(
    val token: OriginalFileToken,
    val canonicalDirectChild: Boolean?,
    val regularNonLink: Boolean?,
    val fullyClosed: Boolean?,
    val readbackComplete: Boolean?,
    val length: Long?,
    val sha256: String?,
)

internal enum class OriginalEligibilityFailure {
    StaleOwner, InvalidMetadata, TrustUnavailable, InstalledMismatch, NotNewer,
    SignerMismatch, FileMismatch, ArchiveMismatch, SignatureUnverified, FreshObservationChanged,
}

internal sealed interface OriginalEligibility<out T> {
    class Allowed<T>(val value: T) : OriginalEligibility<T>
    data class Denied(val reason: OriginalEligibilityFailure) : OriginalEligibility<Nothing>
}

/**
 * Pure serialized owner. All members require the provided Main/serialized assertion.
 * Future actual integration must invalidate before cancellation, attach structured workers
 * and retain a session lease until actual cleanup completes. This model creates no Job,
 * opens no file and does not itself authorize Android installation.
 */
internal class OriginalArchiveEligibilityOwner(private val requireMain: () -> Unit) {
    class Check internal constructor(internal val localVersion: String)

    class Offer internal constructor(
        internal val check: OriginalUpdateCheckProtocol.Result.Verified,
        internal val localVersion: String,
    )

    class Download internal constructor(
        internal val offer: Offer,
        internal val pin: OriginalSignerSet,
        internal val installed: OriginalInstalledEvidence,
        val fileToken: OriginalFileToken,
    )

    class Accepted internal constructor(
        internal val download: Download,
        internal val archive: OriginalArchiveEvidence,
        internal val file: OriginalFileEvidence,
    )

    /** One-use pure handoff marker; not an OS install permission or file lease. */
    class Install internal constructor(internal val accepted: Accepted)

    /** Exact Main C1 one-use marker consumption; not an OS commit permit. */
    class CommitConsent private constructor(internal val accepted:Accepted) {
        private val live=AtomicBoolean(true)
        internal fun matchesLive(expected:Accepted):Boolean = accepted===expected&&live.get()
        internal fun requireLive(expected:Accepted) {
            if(!matchesLive(expected))throw java.util.concurrent.CancellationException("Original update consent revoked")
        }
        internal fun claim(expected:Accepted):Boolean =
            accepted===expected && live.compareAndSet(true,false)
        internal fun revoke() { live.set(false) }
        companion object {
            internal fun consume(owner:OriginalArchiveEligibilityOwner,marker:Install):CommitConsent? {
                if(!owner.consumeInstall(marker))return null
                owner.commitConsent?.revoke()
                return CommitConsent(marker.accepted).also { owner.commitConsent=it }
            }
        }
    }

    private var checking: Check? = null
    private var offer: Offer? = null
    private var download: Download? = null
    private var accepted: Accepted? = null
    private var install: Install? = null
    private var commitConsent:CommitConsent?=null
    private fun revokeConsent() { commitConsent?.revoke();commitConsent=null }

    private fun clear() {
        revokeConsent()
        checking = null
        offer = null
        download = null
        accepted = null
        install = null
    }

    /** Invalidate current generations only, not permanent disposal. A real disposed lifecycle owner
     * must reject future beginCheck calls on this old root. No old receipt/file may become current. */
    fun invalidate() {
        requireMain()
        clear()
    }

    /** Explicit new check; old current results/file markers are invalidated immediately. */
    fun beginCheck(localVersion: String): OriginalEligibility<Check> {
        requireMain()
        clear()
        if (versionParts(localVersion) == null) return denied(OriginalEligibilityFailure.InvalidMetadata)
        return OriginalEligibility.Allowed(Check(localVersion).also { checking = it })
    }

    /**
     * Future current B worker must deliver its own exact result associated with this check ticket.
     * Result.Verified remains an internal assertion, not a real transport or APK provenance proof.
     */
    fun publishOffer(current: Check, check: OriginalUpdateCheckProtocol.Result.Verified): OriginalEligibility<Offer> {
        requireMain()
        if (checking !== current) return denied(OriginalEligibilityFailure.StaleOwner)
        checking = null // terminal check publication consumes only this exact ticket
        val descriptor = check.descriptor
        if (!validDescriptor(descriptor)) return denied(OriginalEligibilityFailure.InvalidMetadata)
        val local = versionParts(current.localVersion) ?: return denied(OriginalEligibilityFailure.InvalidMetadata)
        val remote = versionParts(descriptor.versionName) ?: return denied(OriginalEligibilityFailure.InvalidMetadata)
        if (compare(remote, local) <= 0) return denied(OriginalEligibilityFailure.NotNewer)
        return OriginalEligibility.Allowed(Offer(check, current.localVersion).also { offer = it })
    }

    /** Explicit download intent; this pure model performs no effects. */
    fun beginDownload(current: Offer, trusted: OriginalSignerPin?, installed: OriginalInstalledEvidence?): OriginalEligibility<Download> {
        requireMain()
        if (offer !== current || download != null) return denied(OriginalEligibilityFailure.StaleOwner)
        // A new explicit download invalidates any prior accepted file/install marker.
        revokeConsent()
        accepted = null
        install = null
        val pin = trusted?.fullCurrent ?: return denied(OriginalEligibilityFailure.TrustUnavailable)
        val failure = installedFailure(current, pin, installed)
        if (failure != null) return denied(failure)
        val ticket = Download(current, pin, checkNotNull(installed), OriginalFileToken())
        download = ticket
        return OriginalEligibility.Allowed(ticket)
    }

    /** Actual future worker must call only after its owned file closed/readback and PM observations. */
    fun acceptDownload(
        ticket: Download,
        trusted: OriginalSignerPin?,
        installed: OriginalInstalledEvidence?,
        archive: OriginalArchiveEvidence?,
        file: OriginalFileEvidence?,
    ): OriginalEligibility<Accepted> {
        requireMain()
        if (offer !== ticket.offer || download !== ticket) return denied(OriginalEligibilityFailure.StaleOwner)
        download = null // terminal result consumes this exact download ticket, success or failure
        val failure = candidateFailure(ticket, trusted, installed, archive, file)
        if (failure != null) return denied(failure)
        val ready = Accepted(ticket, checkNotNull(archive), checkNotNull(file))
        accepted = ready
        return OriginalEligibility.Allowed(ready)
    }

    /** Explicit fresh install check; cached download acceptance alone cannot produce a marker. */
    fun prepareInstall(
        current: Accepted,
        trusted: OriginalSignerPin?,
        installed: OriginalInstalledEvidence?,
        archive: OriginalArchiveEvidence?,
        file: OriginalFileEvidence?,
    ): OriginalEligibility<Install> {
        requireMain()
        if (accepted !== current || offer !== current.download.offer || download != null) {
            return denied(OriginalEligibilityFailure.StaleOwner)
        }
        revokeConsent()
        install = null // a new attempt invalidates any prior unconsumed handoff
        val failure = candidateFailure(current.download, trusted, installed, archive, file)
        if (failure != null) return denied(failure)
        if (archive != current.archive || file != current.file) {
            return denied(OriginalEligibilityFailure.FreshObservationChanged)
        }
        return OriginalEligibility.Allowed(Install(current).also { install = it })
    }

    /** Exact and one-use. Actual fresh recheck/handoff proximity and OS flow remain separate. */
    fun consumeInstall(marker: Install): Boolean {
        requireMain()
        if (install !== marker || accepted !== marker.accepted || offer !== marker.accepted.download.offer) return false
        install = null
        return true
    }

    private fun installedFailure(
        current: Offer, pin: OriginalSignerSet, installed: OriginalInstalledEvidence?,
    ): OriginalEligibilityFailure? {
        if (installed == null || installed.packageName != PACKAGE ||
            installed.versionName != current.localVersion ||
            installed.versionCode == null || installed.versionCode <= 0L
        ) return OriginalEligibilityFailure.InstalledMismatch
        if (installed.currentSigners != pin) return OriginalEligibilityFailure.SignerMismatch
        return null
    }

    private fun candidateFailure(
        ticket: Download,
        trusted: OriginalSignerPin?,
        installed: OriginalInstalledEvidence?,
        archive: OriginalArchiveEvidence?,
        file: OriginalFileEvidence?,
    ): OriginalEligibilityFailure? {
        val pin = trusted?.fullCurrent ?: return OriginalEligibilityFailure.TrustUnavailable
        if (pin != ticket.pin) return OriginalEligibilityFailure.SignerMismatch
        installedFailure(ticket.offer, pin, installed)?.let { return it }
        if (installed != ticket.installed) return OriginalEligibilityFailure.FreshObservationChanged
        val descriptor = ticket.offer.check.descriptor
        if (file == null || file.token !== ticket.fileToken ||
            file.canonicalDirectChild != true || file.regularNonLink != true ||
            file.fullyClosed != true || file.readbackComplete != true ||
            file.length != descriptor.apk.size || file.sha256 != descriptor.apk.sha256
        ) return OriginalEligibilityFailure.FileMismatch
        if (archive == null || archive.packageName != PACKAGE || archive.versionName != descriptor.versionName ||
            archive.monolithic != true || archive.versionCode == null || archive.versionCode <= 0L
        ) return OriginalEligibilityFailure.ArchiveMismatch
        // PM certificate extraction, matching pins/history, and package metadata alone cannot prove
        // full signature integrity. Future trusted verification must cover exact file bytes and minSDK24.
        if (archive.signatureVerified != true) return OriginalEligibilityFailure.SignatureUnverified
        if (archive.currentSigners != pin) return OriginalEligibilityFailure.SignerMismatch
        if (archive.versionCode <= checkNotNull(ticket.installed.versionCode)) return OriginalEligibilityFailure.NotNewer
        return null
    }

    private fun denied(failure: OriginalEligibilityFailure) = OriginalEligibility.Denied(failure)

    companion object {
        private const val PACKAGE = "cn.levanll.stoveside"
        private const val API = "https://api.github.com/repos/Levanll/StoveSide/releases"
        private const val WEB = "https://github.com/Levanll/StoveSide/releases"
        private val digest = Regex("[0-9a-f]{64}")

        private fun versionParts(name: String): List<Int>? {
            if (name.length !in 5..32) return null
            if (parseCanonicalUpdateVersion("v$name") != name) return null
            return name.split('.').map { it.toIntOrNull() ?: return null }
        }

        private fun compare(a: List<Int>, b: List<Int>): Int {
            for (i in 0..2) if (a[i] != b[i]) return if (a[i] > b[i]) 1 else -1
            return 0
        }

        /** Defense in depth for internal copied descriptors; no checksum provenance claim. */
        private fun validDescriptor(d: OriginalReleaseMetadata.Descriptor): Boolean {
            if (d.id <= 0L || parseCanonicalUpdateVersion(d.tag) != d.versionName ||
                d.apk.id <= 0L || d.checksum.id <= 0L || d.apk.id == d.checksum.id ||
                d.apk.name != "StoveSide-${d.versionName}.apk" || d.checksum.name != "SHA256SUMS" ||
                d.apk.size !in 1L..OriginalReleaseMetadata.MAX_APK_BYTES ||
                d.checksum.size !in 1L..OriginalReleaseMetadata.MAX_CHECKSUM_BYTES.toLong() ||
                !digest.matches(d.apk.sha256) || !digest.matches(d.checksum.sha256)
            ) return false
            return listOf(d.apk, d.checksum).all {
                it.apiUrl == "$API/assets/${it.id}" && it.browserUrl == "$WEB/download/${d.tag}/${it.name}"
            }
        }
    }
}
