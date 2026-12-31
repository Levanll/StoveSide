package cn.levanll.stoveside.update

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Inactive native archive adapter for one exact C1 download token.
 * No network, installer, exported path, URI or root/UI integration.
 * Current checkpoint must throw on revoked exact owner; structured worker
 * completion and cleanup quarantine are the responsibility of the future bridge.
 */
internal class AndroidOriginalArchiveInspector(
    context: Context,
    private val ticket: OriginalArchiveEligibilityOwner.Download,
    private val checkpoint: () -> Unit,
    clock: () -> Long,
    source: OriginalPrivateApkStage.ArtifactSource,
    /** Actual integration must bind exact process worker sticky quarantine. */
    private val onUnconfirmedCleanup: () -> Unit = {},
    private val commitBinding:OriginalUpdateWorkerBinding?=null,
) {
    private val app = context.applicationContext
    private val store = AndroidPrivateApkStore(app)
    private val stage = OriginalPrivateApkStage(ticket, checkpoint, clock, source, store,onUnconfirmedCleanup)
    private val gate = AtomicBoolean(false)
    private var stagedInstall: PreparedInstallSession? = null
    private var stagedTarget: OriginalPackageSessionStage? = null
    private var stagedReceipt: OriginalPackageSessionStage.Prepared? = null
    private var stagedSource:OriginalPrivateApkStage.Receipt?=null
    private var stagedVerified:VerifiedInputs?=null
    private var stagedAccepted:OriginalArchiveEligibilityOwner.Accepted?=null
    private var stagedKnownReceipt:AndroidOriginalInstallFenceStore.Receipt?=null
    private var stagedStatusAdmission:AndroidOriginalInstallFenceStore.StatusAdmission?=null
    private var preparationAttempt:PreparationAttempt?=null
    private var preparationStarted=false
    private var preparationUnconfirmed=false
    private var stagedAllocation:AndroidOriginalInstallFenceStore.AllocationAdmission?=null
    private var finalCommitAttempted=false
    private var finalCommitWorker:OriginalUpdateProcessSession.Worker?=null
    private var finalCommitFresh:OriginalPackageSessionStage.FreshReadback?=null
    private var finalCommitSender:AndroidOriginalCommitStatusSender.Taken?=null
    private var sourceRetirementAttempted=false
    private var retiredSource:SourceRetirement?=null
    private var retiredStageWitness:RetiredStageWitness?=null
    private var retiredStageAttempt=RetiredStageAttempt()

    /** Exact one preparation actor token retained before any Session effect. */
    internal class PreparationAttempt internal constructor(
        internal val accepted:OriginalArchiveEligibilityOwner.Accepted,
        internal val source:OriginalPrivateApkStage.Receipt,
        private val originatingWorker:OriginalUpdateProcessSession.Worker,
    ) {
        internal fun belongsTo(worker:OriginalUpdateProcessSession.Worker):Boolean = originatingWorker===worker
    }
    /** Opaque exact OS session ownership, not an install/commit permit. */
    internal class PreparedInstallSession internal constructor()
    /** Actual stage-local report and historical durable Known reference only;
     * no aggregate/marker/terminal clearance authority. */
    internal data class PreparationDisposition(val session:OriginalPackageSessionStage.PhysicalDisposition,
        val known:AndroidOriginalInstallFenceStore.Receipt?)
    internal sealed interface PreparationResult {
        class Ready(val prepared:PreparedInstallSession,val known:AndroidOriginalInstallFenceStore.Receipt):PreparationResult
        class Refused(val physical:PreparationDisposition):PreparationResult
        data object NotAdmitted:PreparationResult
    }

    /** Source physically retired while exact prepared Session stays owned.
     * Verified file is a historical pre-disposal witness, NOT a live file
     * or C1 install/commit authority. Future exact assembly must bind it. */
    internal class SourceRetirement internal constructor(
        internal val prepared:PreparedInstallSession,
        internal val verified:VerifiedInputs,
        internal val stagedReadback:OriginalPackageSessionStage.FreshReadback,
    )
    /** Claim before any external effect, including first installed/disposition
     * observation. A refusal/null/throw never reopens this exact attempt. */
    internal class RetiredStageAttempt {
        private val attempted=AtomicBoolean(false)
        fun isUnused():Boolean=!attempted.get()
        fun <T> run(block:()->T?):T? = if(attempted.compareAndSet(false,true))block() else null
    }
    internal class RetiredStageWitness internal constructor(
        internal val retirement:SourceRetirement,
        internal val stagedReadback:OriginalPackageSessionStage.FreshReadback,
        internal val installed:OriginalInstalledEvidence,
    )

    internal data class MetadataOnly(val packageName: String, val versionName: String, val versionCode: Long)
    internal data class SignedObservation(
        val metadata: MetadataOnly,
        val currentSigners: OriginalSignerSet,
        val debuggable: Boolean,
    )
    internal data class VerifiedInputs(
        val installed: OriginalInstalledEvidence,
        val archive: OriginalArchiveEvidence,
        val file: OriginalFileEvidence,
    )

    internal fun download(): OriginalPrivateApkStage.Result =
        serialized(OriginalPrivateApkStage.Result.NotAdmitted) { stage.stage() }

    /** Exact stage-local physical disposition, not signature/resource-wide proof. */
    internal fun physicalDisposition(receipt: OriginalPrivateApkStage.Receipt?):
        OriginalPrivateApkStage.PhysicalDisposition =
        serialized(OriginalPrivateApkStage.PhysicalDisposition.Unavailable) {
            if (stageBlocksSource()) OriginalPrivateApkStage.PhysicalDisposition.Unavailable
            else stage.physicalDisposition(receipt)
        }
    internal fun discard(receipt: OriginalPrivateApkStage.Receipt): OriginalPrivateApkStage.Result =
        serialized(OriginalPrivateApkStage.Result.NotAdmitted) {
            if (stageBlocksSource()) OriginalPrivateApkStage.Result.NotAdmitted
            else stage.discard(receipt)
        }

    internal data class InstalledArtifact(val installed:OriginalInstalledEvidence,val bytes:Long,val sha256:String)

    companion object {
        private const val PACKAGE = "cn.levanll.stoveside"
        private const val DEBUG_PACKAGE = "cn.levanll.stoveside.debug"
        // Independent old public v1.0.7 APK full apksigner verify, minSDK24,
        // identical current signer sets API24–27/28–32/33–34:
        // run 52160539757 / job 161292181558; SHA256 d5a98668...d39575d.
        private const val SIGNER =
            "c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a"
        internal fun trustedOriginalPin(): OriginalSignerPin =
            checkNotNull(OriginalSignerPin.fromTrustedEvidence(listOf(SIGNER)))

        internal fun knownOwnPackage(context: Context): Boolean =
            when (context.packageName) {
                PACKAGE -> !debug(context.applicationInfo)
                DEBUG_PACKAGE -> debug(context.applicationInfo)
                else -> false
            }

        private fun debug(info: ApplicationInfo): Boolean =
            info.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

        @Suppress("DEPRECATION")
        internal fun signingFlags(): Int =
            if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES

        private val HEX = "0123456789abcdef"
        private fun hash(certificate: ByteArray): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(certificate)
            return buildString(64) {
                for (b in bytes) {
                    val u = b.toInt() and 255
                    append(HEX[u ushr 4]); append(HEX[u and 15])
                }
            }
        }
        internal fun installedOriginal(context: Context, checkpoint: () -> Unit): OriginalInstalledEvidence? {
            val app = context.applicationContext
            if (app.packageName != PACKAGE || !knownOwnPackage(app) ||
                app.applicationInfo.uid != Process.myUid()) return null
            checkpoint()
            var info: PackageInfo? = null
            var failure: Throwable? = null
            try {
                @Suppress("DEPRECATION")
                info = app.packageManager.getPackageInfo(PACKAGE, signingFlags())
            } catch (t: Throwable) { failure = t }
            try { checkpoint() } catch (t: Throwable) { failure = failure?.let { merge(it,t) } ?: t }
            failure?.let { throw it }
            val packageInfo = info ?: return null
            val observed = signed(packageInfo) ?: return null
            if (observed.metadata.packageName != PACKAGE || observed.debuggable ||
                packageInfo.applicationInfo?.uid != Process.myUid() ||
                observed.currentSigners != trustedOriginalPin().fullCurrent) return null
            return OriginalInstalledEvidence(observed.metadata.packageName,
                observed.metadata.versionName, observed.metadata.versionCode, observed.currentSigners)
        }

        /** Exact installed monolithic original base APK, bounded read and sole close. */
        internal fun installedOriginalArtifact(context:Context,expectedBytes:Long,checkpoint:()->Unit):InstalledArtifact? {
            val app=context.applicationContext
            if(Build.VERSION.SDK_INT!=34||expectedBytes !in 1L..OriginalReleaseMetadata.MAX_APK_BYTES)return null
            fun <T> checked(effect:()->T):T {
                checkpoint()
                val value=try{effect()}catch(t:Throwable){
                    try{checkpoint()}catch(late:Throwable){throw merge(t,late)}
                    throw t
                }
                checkpoint();return value
            }
            fun base():java.io.File? {
                @Suppress("DEPRECATION")
                val info=checked{app.packageManager.getApplicationInfo(PACKAGE,0)}
                val path=info.sourceDir?:return null
                val file=java.io.File(path)
                val running=app.applicationInfo
                return file.takeIf{info.packageName==PACKAGE&&info.uid==Process.myUid()&&
                    info.flags and ApplicationInfo.FLAG_DEBUGGABLE==0&&info.splitSourceDirs.isNullOrEmpty()&&
                    running.flags and ApplicationInfo.FLAG_DEBUGGABLE==0&&running.uid==Process.myUid()&&
                    running.splitSourceDirs.isNullOrEmpty()&&file.path==path&&file.isAbsolute&&file.name=="base.apk"&&
                    path.length in 1..4096&&file.path.split(java.io.File.separatorChar).none{it=="."||it==".."}&&
                    running.sourceDir==path&&info.publicSourceDir==path&&running.publicSourceDir==path}
            }
            val installed=installedOriginal(app,checkpoint)?:return null
            val file=base()?:return null
            fun node(stat:android.system.StructStat)=stat.st_dev to stat.st_ino
            val prior=checked{android.system.Os.lstat(file.path)}
            if(!android.system.OsConstants.S_ISREG(prior.st_mode)||prior.st_size!=expectedBytes||prior.st_nlink<1L)return null
            checkpoint()
            val fd=try{android.system.Os.open(file.path,android.system.OsConstants.O_RDONLY or
                android.system.OsConstants.O_NOFOLLOW or android.system.OsConstants.O_NONBLOCK or android.system.OsConstants.O_CLOEXEC,0)}
            catch(t:Throwable){try{checkpoint()}catch(late:Throwable){throw merge(t,late)};throw t}
            var primary:Throwable?=null
            try {
                checkpoint()
                fun exact():Boolean {
                    val a=checked{android.system.Os.fstat(fd)}
                    val b=checked{android.system.Os.lstat(file.path)}
                    return android.system.OsConstants.S_ISREG(a.st_mode)&&android.system.OsConstants.S_ISREG(b.st_mode)&&
                        node(a)==node(prior)&&node(b)==node(prior)&&a.st_size==expectedBytes&&b.st_size==expectedBytes&&
                        a.st_nlink>=1L&&b.st_nlink==a.st_nlink&&a.st_uid==b.st_uid&&a.st_mode==b.st_mode&&
                        a.st_mtime==b.st_mtime&&a.st_ctime==b.st_ctime&&a.st_mtime==prior.st_mtime&&a.st_ctime==prior.st_ctime
                }
                if(!exact()||checked{android.system.Os.lseek(fd,0L,android.system.OsConstants.SEEK_SET)}!=0L)return null
                val started=checked{android.os.SystemClock.elapsedRealtime()}
                if(started<0L)return null
                fun within():Boolean {
                    val now=checked{android.os.SystemClock.elapsedRealtime()}
                    return now>=started&&now-started<60_000L
                }
                val digest=MessageDigest.getInstance("SHA-256")
                val buffer=ByteArray(32768)
                var count=0L
                while(count<expectedBytes) {
                    if(!within())return null
                    val wanted=minOf(buffer.size.toLong(),expectedBytes-count).toInt()
                    val got=checked{android.system.Os.read(fd,buffer,0,wanted)}
                    if(got !in 1..wanted)return null
                    digest.update(buffer,0,got);count+=got
                }
                if(!within()||checked{android.system.Os.read(fd,buffer,0,1)}!=0||!exact()||
                    installedOriginal(app,checkpoint)!=installed||base()!=file||!exact()||!within())return null
                return InstalledArtifact(installed,count,digest.digest().joinToString(""){"%02x".format(it.toInt() and 255)})
            } catch(t:Throwable){primary=t;throw t}
            finally {
                var failure=primary
                try{android.system.Os.close(fd)}catch(close:Throwable){failure=failure?.let{merge(it,close)}?:close}
                try{checkpoint()}catch(stale:Throwable){failure=failure?.let{merge(it,stale)}?:stale}
                if(failure!=null&&failure!==primary)throw checkNotNull(failure)
            }
        }

        @Suppress("DEPRECATION")
        private fun metadata(info: PackageInfo): MetadataOnly? {
            val application = info.applicationInfo ?: return null
            if (!info.splitNames.isNullOrEmpty() || !application.splitSourceDirs.isNullOrEmpty() ||
                application.packageName != info.packageName) return null
            val name = info.versionName ?: return null
            val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
            if (parseCanonicalUpdateVersion("v$name") != name || code <= 0L ||
                info.packageName !in setOf(PACKAGE, DEBUG_PACKAGE)) return null
            return MetadataOnly(info.packageName, name, code)
        }

        @Suppress("DEPRECATION")
        private fun signed(info: PackageInfo): SignedObservation? {
            val metadata = metadata(info) ?: return null
            val application = info.applicationInfo ?: return null
            val signers = if (Build.VERSION.SDK_INT >= 28) {
                val signing = info.signingInfo ?: return null
                val current = signing.apkContentsSigners ?: return null
                // Require consistency of the public multiple-signers witness and the
                // complete current signer array. Never fall back to rotation history.
                if (current.size !in 1..8 || signing.hasMultipleSigners() != (current.size > 1)) return null
                current
            } else info.signatures
            if (signers == null || signers.size !in 1..8) return null
            val digests = ArrayList<String>(signers.size)
            for (signer in signers) {
                val certificate = signer?.toByteArray() ?: return null
                if (certificate.size !in 1..32768) return null
                digests.add(hash(certificate))
            }
            return SignedObservation(metadata, OriginalSignerSet.capture(digests) ?: return null, debug(application))
        }

        /** Exact stage-local disposition seam used by source retirement.
         * Caller already bound exact prepared/source identities. A typed
         * discard result is never physical proof; always independently read
         * exact terminal disposition even after exception/CE/fatal. */
        internal fun discardSourceWithPhysicalProof(
            discard:()->OriginalPrivateApkStage.Result,
            observe:()->OriginalPrivateApkStage.PhysicalDisposition,
            onUnknown:()->Unit,
        ):Boolean {
            var failure:Throwable?=null
            try { discard() } catch(t:Throwable) { failure=t }
            var disposition=OriginalPrivateApkStage.PhysicalDisposition.Unavailable
            try { disposition=observe() }
            catch(t:Throwable) { failure=failure?.let { merge(it,t) }?:t }
            if(disposition==OriginalPrivateApkStage.PhysicalDisposition.Unavailable ||
                disposition==OriginalPrivateApkStage.PhysicalDisposition.NoAttempt) {
                try { onUnknown() } catch(t:Throwable) {failure=failure?.let { merge(it,t) }?:t}
            }
            // Unconfirmed already signalled by C2; do not duplicate notification.
            failure?.let { throw it }
            return disposition==OriginalPrivateApkStage.PhysicalDisposition.Cleared
        }

        /** Mark actual retained native PM resource uncertainty immediately
         * after native return/throw, before the final recheck can see a C1
         * revocation. No generic unlink or positive physical evidence here. */
        internal fun <T> observeRetainedArchive(preserve:Boolean,observe:()->T?,
            uncertain:()->Boolean,mark:()->Unit):T? {
            if(!preserve)return observe()
            var result:T?=null
            var failure:Throwable?=null
            try{result=observe()}catch(t:Throwable){failure=t}
            val held=try{uncertain()}catch(t:Throwable){failure=failure?.let{merge(it,t)}?:t;true}
            if(held) {
                try{mark()}catch(t:Throwable){failure=failure?.let{merge(it,t)}?:t}
                if(failure==null)failure=java.io.IOException("Original retained source resource unconfirmed")
            }
            failure?.let{throw it}
            return result
        }

        /** Preserve exact source throughout any retained/ambiguous Session
         * observation. PM failure or revocation never invokes generic unlink
         * in this lane, including if the final sealed recheck also throws. */
        internal fun <T> exactArchiveObservation(retainSource:()->Boolean,current:()->Boolean,
            observe:()->T?,discard:()->Unit):T? {
            val preserve=retainSource()
            if(!current())return null
            var result:T?=null
            var failure:Throwable?=null
            try{result=observe()}catch(t:Throwable){failure=t}
            var exact=false
            try{exact=current()}catch(t:Throwable){failure=failure?.let{merge(it,t)}?:t}
            failure?.let{failed->
                if(failed is CancellationException||failed !is Exception) {
                    val held=try{preserve||retainSource()}catch(t:Throwable){throw merge(failed,t)}
                    if(!held)try{discard()}catch(cleanup:Throwable){throw merge(failed,cleanup)}
                }
                throw failed
            }
            return result.takeIf{exact}
        }

        private fun priority(t: Throwable) = when {
            t !is Exception -> 3
            t is CancellationException -> 2
            else -> 1
        }
        private fun merge(first: Throwable, later: Throwable): Throwable {
            if (first === later) return first
            return if (priority(later) > priority(first)) {
                later.addSuppressed(first); later
            } else { first.addSuppressed(later); first }
        }

    }

    /** Public platform verification of same closed hashed bytes; diagnostic only.
     * Debug evidence can be observed but cannot supply production eligibility. */
    internal fun archiveObservation(receipt: OriginalPrivateApkStage.Receipt): SignedObservation? =
        serialized<SignedObservation?>(null) {
            if (stageBlocksSource()) null else safe { signedArchive(receipt) }
        }

    /** Flags zero deliberately expose metadata only, never signature evidence. */
    internal fun unsignedMetadataOnly(receipt: OriginalPrivateApkStage.Receipt): MetadataOnly? =
        serialized<MetadataOnly?>(null) {
            if (stageBlocksSource()) null else safe { exactArchive(receipt,0)?.let { metadata(it) } }
        }

    /** Production current installed witness; no debug pin override or rotation history. */
    internal fun installedObservation(): OriginalInstalledEvidence? =
        serialized<OriginalInstalledEvidence?>(null) { safe { installed() } }

    /** C1 input witness only, not an install permission or publication.
     * Only exact current closed artifact, actual nondebug original binary and
     * independently pinned full singleton current signer may pass. */
    internal fun verify(receipt: OriginalPrivateApkStage.Receipt): VerifiedInputs? =
        serialized<VerifiedInputs?>(null) {
            if (stageBlocksSource()) null else safe { verifyExact(receipt) }
        }

    private fun verifyExact(receipt: OriginalPrivateApkStage.Receipt): VerifiedInputs? {
        if (receipt.download !== ticket || ticket.pin != trustedOriginalPin().fullCurrent ||
            !current(receipt)) return null
        val before = installed() ?: return null
        if (before != ticket.installed) return null
        val archive = signedArchive(receipt) ?: return null
        val after = installed() ?: return null
        if (after != before || archive.debuggable || archive.metadata.packageName != PACKAGE ||
            archive.metadata.versionName != ticket.offer.check.descriptor.versionName ||
            archive.metadata.versionCode <= checkNotNull(before.versionCode) ||
            archive.currentSigners != ticket.pin || !current(receipt)) return null
        return VerifiedInputs(before, OriginalArchiveEvidence(
            archive.metadata.packageName, archive.metadata.versionName, archive.metadata.versionCode,
            archive.currentSigners, monolithic = true, signatureVerified = true,
        ), receipt.file)
    }

    /** Exact Session stage whether still retained, failed, cleared or
     * irreversible. Never allow generic source cleanup while ambiguous. */
    private fun stageBlocksSource():Boolean {
        if(stagedInstall!=null||preparationUnconfirmed)return true
        return when(stagedTarget?.physicalDisposition()) {
            null,OriginalPackageSessionStage.PhysicalDisposition.NoAttempt,
            OriginalPackageSessionStage.PhysicalDisposition.NoAllocation,
            is OriginalPackageSessionStage.PhysicalDisposition.Cleared->false
            else->true
        }
    }

    /** Actual bound actor obtains exact token BEFORE any Session allocation.
     * One attempt per retained accepted source; no file/OS effect here. */
    internal fun beginPreparation(accepted:OriginalArchiveEligibilityOwner.Accepted,
        receipt:OriginalPrivateApkStage.Receipt,worker:OriginalUpdateProcessSession.Worker):PreparationAttempt? =
        serialized<PreparationAttempt?>(null) {
            if(preparationAttempt!=null||stagedInstall!=null||accepted.download!==ticket||
                receipt.download!==ticket||accepted.file!=receipt.file||app.packageName!=PACKAGE||
                Build.VERSION.SDK_INT!=34||worker.kind!=OriginalUpdateProcessSession.Kind.Operation||
                commitBinding?.exactCommitWorker(worker)!=true)return@serialized null
            checkpoint();worker.checkpoint()
            PreparationAttempt(accepted,receipt,worker).also {
                preparationAttempt=it;stagedAccepted=accepted;stagedSource=receipt
            }
        }

    /** Retained exact physical disposition survives null/ordinary/CE/fatal
     * paths and the old operation's actual drain. Read-only, not terminal proof. */
    internal fun preparationDisposition(current:PreparationAttempt):PreparationDisposition =
        serialized(PreparationDisposition(OriginalPackageSessionStage.PhysicalDisposition.Unavailable,null)) {
            preparationDispositionLocked(current)
        }
    /** Exact C2 source report for the same actor even after Session detach.
     * Read only; generic source disposal still blocked by ambiguous Session. */
    internal fun preparationSourceDisposition(current:PreparationAttempt):OriginalPrivateApkStage.PhysicalDisposition =
        serialized(OriginalPrivateApkStage.PhysicalDisposition.Unavailable) {
            if(preparationAttempt!==current||stagedSource!==current.source)OriginalPrivateApkStage.PhysicalDisposition.Unavailable
            else stage.physicalDisposition(current.source)
        }
    private fun preparationDispositionLocked(current:PreparationAttempt):PreparationDisposition {
        if(preparationAttempt!==current)return PreparationDisposition(OriginalPackageSessionStage.PhysicalDisposition.Unavailable,null)
        val physical=if(preparationUnconfirmed)OriginalPackageSessionStage.PhysicalDisposition.Unconfirmed
            else stagedTarget?.physicalDisposition()?:if(preparationStarted)
            OriginalPackageSessionStage.PhysicalDisposition.NoAllocation else OriginalPackageSessionStage.PhysicalDisposition.NoAttempt
        return PreparationDisposition(physical,stagedAllocation?.retainedKnownReceipt())
    }

    /** The PackageManager effect is bracketed even on ordinary/fatal failure;
     * actual preparation binding observes the exact C1 revocation here. */
    private fun canRequestInstallsChecked():Boolean {
        checkpoint()
        val result=try{app.packageManager.canRequestPackageInstalls()}
        catch(t:Throwable){try{checkpoint()}catch(late:Throwable){throw merge(t,late)};throw t}
        checkpoint()
        return result
    }

    /** Inactive actual native session copy, exact typed stage disposition.
     * Concrete actual Claim/Known gate remains mandatory. No generic null
     * cleanup claim on exception; caller retains the exact preparation token. */
    internal fun prepareInstallSession(current:PreparationAttempt,
        worker:OriginalUpdateProcessSession.Worker,lease:AndroidOriginalInstallFenceStore.Lease,
        claimReceipt:AndroidOriginalInstallFenceStore.Receipt):PreparationResult =
        serialized<PreparationResult>(PreparationResult.NotAdmitted) {
            if(preparationAttempt!==current||!current.belongsTo(worker)||preparationStarted||stagedInstall!=null||
                worker.kind!=OriginalUpdateProcessSession.Kind.Operation||commitBinding?.exactCommitWorker(worker)!=true)
                return@serialized PreparationResult.NotAdmitted
            preparationStarted=true
            fun refused()=PreparationResult.Refused(preparationDispositionLocked(current))
            val accepted=current.accepted
            val receipt=current.source
            try {
                if(!canRequestInstallsChecked())return@serialized refused()
                val verified=verifyExact(receipt)?:return@serialized refused()
                if(accepted.archive!=verified.archive||accepted.file!=verified.file)return@serialized refused()
                val bytes=verified.file.length?:return@serialized refused()
                val digest=verified.file.sha256?:return@serialized refused()
                val held=claimReceipt.observation as? OriginalInstallFenceWire.Observation.Held ?:return@serialized refused()
                val claim=OriginalInstallFenceWire.Claim(held.claim.token,
                    verified.installed.versionName?:return@serialized refused(),verified.installed.versionCode?:return@serialized refused(),
                    verified.archive.versionName?:return@serialized refused(),verified.archive.versionCode?:return@serialized refused(),
                    bytes,digest)
                if(held.stage!=OriginalInstallFenceWire.Stage.ClaimOnly||held.claim!=claim||held.known!=null)
                    return@serialized refused()
                checkpoint();worker.checkpoint();worker.beforePossibleResource()
                val allocation=lease.beginSessionAllocation(worker,claimReceipt,claim)
                stagedAllocation=allocation
                val target=OriginalPackageSessionStage(bytes,digest,checkpoint,
                    source={checkpoint();store.openExactSealedRead(ticket.fileToken)},
                    onUnconfirmed=onUnconfirmedCleanup,port=AndroidOriginalPackageSessionPort(app,allocation),
                    commitInspector=this@AndroidOriginalArchiveInspector)
                stagedTarget=target // retain exact stage BEFORE prepare can allocate/throw
                val ready=(target.prepare() as? OriginalPackageSessionStage.Result.Ready)?.prepared
                    ?:return@serialized refused()
                var keep=false
                var terminal:Throwable?=null
                try {
                    val known=allocation.knownReceipt(ready.sessionId)
                    val knownHeld=known.observation as? OriginalInstallFenceWire.Observation.Held
                    if(knownHeld!=null&&knownHeld.stage==OriginalInstallFenceWire.Stage.Known&&knownHeld.claim==claim&&
                        knownHeld.known?.sessionId==ready.sessionId&&this.current(receipt)&&installed()==verified.installed) {
                        checkpoint()
                        val prepared=PreparedInstallSession()
                        stagedReceipt=ready;stagedVerified=verified;stagedKnownReceipt=known;stagedStatusAdmission=null
                        finalCommitAttempted=false;sourceRetirementAttempted=false
                        retiredSource=null;retiredStageWitness=null;retiredStageAttempt=RetiredStageAttempt()
                        stagedInstall=prepared;keep=true
                        return@serialized PreparationResult.Ready(prepared,known)
                    }
                } catch(t:Throwable) {terminal=t;throw t}
                finally {
                    if(!keep)try {target.discard(ready)}
                    catch(cleanup:Throwable){throw terminal?.let {merge(it,cleanup)}?:cleanup}
                }
                refused() // exact post-discard stage disposition, not cached before finally
            } catch(e:CancellationException) {throw e}
            catch(_:Exception) {refused()}
        }

    /** Read-only fresh same-attempt Session absence, for exact pre-reservation cleanup only.
     * A known absence requires the actual earlier stage-local exact Cleared witness
     * AND the same historical Known ID, then two fresh read-only own-ID nulls.
     * Neither a known ID nor an absent marker authorizes abandon or installed success. */
    internal fun verifyPreparationAbsence(current:PreparationAttempt,worker:OriginalUpdateProcessSession.Worker,
        expectedKnown:AndroidOriginalInstallFenceStore.Receipt?):Boolean = serialized(false) {
        if(preparationAttempt!==current||worker.kind!=OriginalUpdateProcessSession.Kind.Cleanup||
            commitBinding?.exactCommitWorker(worker)!=true||worker.hasCommitReservation()||worker.hasStatusCapabilityRisk())return@serialized false
        val before=preparationDispositionLocked(current)
        if(before.known!==expectedKnown)return@serialized false
        when(val disposition=before.session) {
            OriginalPackageSessionStage.PhysicalDisposition.NoAttempt,
            OriginalPackageSessionStage.PhysicalDisposition.NoAllocation -> expectedKnown==null
            is OriginalPackageSessionStage.PhysicalDisposition.Cleared -> {
                val held=expectedKnown?.observation as? OriginalInstallFenceWire.Observation.Held
                    ?:return@serialized false
                if(held.stage!=OriginalInstallFenceWire.Stage.Known||held.known?.sessionId!=disposition.knownSessionId||
                    disposition.knownSessionId<=0||app.packageName!=PACKAGE||Build.VERSION.SDK_INT!=34)return@serialized false
                worker.checkpoint()
                val installer=app.packageManager.packageInstaller
                val first=installer.getSessionInfo(disposition.knownSessionId)
                worker.checkpoint()
                if(first!=null)return@serialized false
                val second=installer.getSessionInfo(disposition.knownSessionId)
                worker.checkpoint()
                second==null&&preparationDispositionLocked(current)==before
            }
            else->false
        }
    }

    /** Same actual reserved Stage and historical Known, with exact concrete
     * terminal cleanup Worker and private registry admission. No Session
     * mutation, ordinary checkpoint bypass or source/path cleanup. */
    internal fun verifyReservedTerminalAbsence(current:PreparationAttempt,worker:OriginalUpdateProcessSession.Worker,
        admission:OriginalInstallCallbackRegistry.TerminalAdmission,
        expectedKnown:AndroidOriginalInstallFenceStore.Receipt):Boolean = serialized(false) {
        if(preparationAttempt!==current||worker.kind!=OriginalUpdateProcessSession.Kind.TerminalCleanup||
            commitBinding?.exactCommitWorker(worker)!=true)return@serialized false
        val report=preparationDispositionLocked(current)
        val risk=report.session as? OriginalPackageSessionStage.PhysicalDisposition.CommitRisk?:return@serialized false
        val held=expectedKnown.observation as? OriginalInstallFenceWire.Observation.Held?:return@serialized false
        if(report.known!==expectedKnown||held.stage!=OriginalInstallFenceWire.Stage.Known||
            held.known?.sessionId!=risk.knownSessionId||risk.closeUnconfirmed)return@serialized false
        val target=stagedTarget?:return@serialized false
        worker.terminalCheckpoint(admission)
        val absent=target.verifyTerminalAbsence(risk.knownSessionId){worker.terminalCheckpoint(admission)}
        worker.terminalCheckpoint(admission)
        absent&&preparationDispositionLocked(current)==report
    }

    /** Exact referential Known receipt for the same retained prepared Session.
     * Report only; actual same-Lease append and physical source retirement are
     * independent prerequisites for Ready. No caller can synthesize a Known. */
    internal fun preparedKnownReceipt(current:PreparedInstallSession):AndroidOriginalInstallFenceStore.Receipt? =
        serialized<AndroidOriginalInstallFenceStore.Receipt?>(null) {
            if(stagedInstall!==current)null else {checkpoint();stagedKnownReceipt}
        }

    /** Exact prepared+source identity only. Generic discard and generic
     * physicalDisposition remain blocked while any Session is retained. */
    internal fun preparedSourceDisposition(current:PreparedInstallSession,
        source:OriginalPrivateApkStage.Receipt):OriginalPrivateApkStage.PhysicalDisposition =
        serialized(OriginalPrivateApkStage.PhysicalDisposition.Unavailable) {
            if(stagedInstall!==current || stagedSource!==source)OriginalPrivateApkStage.PhysicalDisposition.Unavailable
            else stage.physicalDisposition(source)
        }

    /**
     * Deliberate one-shot exact source retirement BEFORE any future commit.
     * Fresh signed archive/current installed/source proof, independent exact
     * staged bytes readback, then exact source discard and actual physical
     * Cleared disposition. Do not release the Session or aggregate owner.
     * No retry, permission request, commit or installer action.
     */
    internal fun retireSourceForPrepared(current:PreparedInstallSession,
        source:OriginalPrivateApkStage.Receipt):SourceRetirement? = serialized<SourceRetirement?>(null) {
        safe {
            if(stagedInstall!==current || stagedSource!==source || sourceRetirementAttempted)return@safe null
            val target=stagedTarget?:return@safe null
            val ready=stagedReceipt?:return@safe null
            val expected=stagedVerified?:return@safe null
            sourceRetirementAttempted=true
            checkpoint()
            val fresh=verifyExact(source)?:return@safe null
            if(fresh!=expected)return@safe null
            val proof=target.recheckPrepared(ready)?:return@safe null
            if(proof.prepared!==ready || installed()!=fresh.installed || !this.current(source))return@safe null
            checkpoint()
            if(!discardSourceWithPhysicalProof({stage.retire(source,checkpoint)},
                    {stage.physicalDisposition(source)},onUnconfirmedCleanup))return@safe null
            checkpoint()
            if(installed()!=fresh.installed)return@safe null
            val retired=SourceRetirement(current,fresh,proof)
            retiredSource=retired
            retired
        }
    }

    /** Second fresh exact staged readback and installed observation after
     * source is physically gone. Historical file evidence is not revalidated
     * as a live path. No permission, commit, C1 reservation or handoff. */
    internal fun recheckRetiredSource(current:SourceRetirement):RetiredStageWitness? =
        serialized<RetiredStageWitness?>(null) { safe { recheckRetiredSourceLocked(current) } }

    private fun recheckRetiredSourceLocked(current:SourceRetirement):RetiredStageWitness? {
        if(retiredSource!==current||stagedInstall!==current.prepared||retiredStageWitness!=null)return null
        return retiredStageAttempt.run attempt@ {
            val target=stagedTarget?:return@attempt null
            val ready=stagedReceipt?:return@attempt null
            val source=stagedSource?:return@attempt null
            if(current.stagedReadback.prepared!==ready||
                stage.physicalDisposition(source)!=OriginalPrivateApkStage.PhysicalDisposition.Cleared)return@attempt null
            checkpoint()
            val before=installed()?:return@attempt null
            if(before!=current.verified.installed)return@attempt null
            val proof=target.recheckPrepared(ready)?:return@attempt null
            if(proof.prepared!==ready||installed()!=before||
                stage.physicalDisposition(source)!=OriginalPrivateApkStage.PhysicalDisposition.Cleared)return@attempt null
            checkpoint()
            RetiredStageWitness(current,proof,before).also { retiredStageWitness=it }
        }
    }

    /** Exact actual retired source and retained Session, then same-Lease durable
     * Ready readback before one status registration. No platform capability or
     * callback is acquired here. */
    internal fun admitStatusForRetired(current:SourceRetirement,
        worker:OriginalUpdateProcessSession.Worker,lease:AndroidOriginalInstallFenceStore.Lease,
        readyReceipt:AndroidOriginalInstallFenceStore.Receipt):AndroidOriginalInstallFenceStore.StatusAdmission? =
        serialized<AndroidOriginalInstallFenceStore.StatusAdmission?>(null) {
            safe {
                if(retiredSource!==current||stagedInstall!==current.prepared||
                    commitBinding?.exactCommitWorker(worker)!=true||worker.kind!=OriginalUpdateProcessSession.Kind.Operation)
                    return@safe null
                val source=stagedSource?:return@safe null
                val known=stagedKnownReceipt?:return@safe null
                if(known.owner!==lease||installed()!=current.verified.installed||
                    stage.physicalDisposition(source)!=OriginalPrivateApkStage.PhysicalDisposition.Cleared)return@safe null
                checkpoint();worker.checkpoint()
                lease.admitStatusAfterReady(worker,known,readyReceipt).also { stagedStatusAdmission=it }
            }
        }

    /** Concrete exact same inspector/retired Session/current worker check
     * immediately before the future actual private status capability issue. */
    internal fun canIssueStatus(admission:AndroidOriginalInstallFenceStore.StatusAdmission,
        worker:OriginalUpdateProcessSession.Worker):Boolean = serialized(false) {
            safe {
                if(stagedStatusAdmission!==admission||admission.worker!==worker||
                    commitBinding?.exactCommitWorker(worker)!=true)return@safe false
                val current=retiredSource?:return@safe false
                val target=stagedTarget?:return@safe false
                val ready=stagedReceipt?:return@safe false
                val source=stagedSource?:return@safe false
                if(stagedInstall!==current.prepared||current.stagedReadback.prepared!==ready||
                    !target.exactPreparedForStatus(ready)||!canRequestInstallsChecked()||
                    installed()!=current.verified.installed||
                    stage.physicalDisposition(source)!=OriginalPrivateApkStage.PhysicalDisposition.Cleared)return@safe false
                checkpoint();worker.checkpoint();true
            } ?: false
        }

    /** Exact concrete final admission: invoked by the same private Stage after
     * its fresh full unsealed SessionInfo and before Worker CAS. Not an arbitrary
     * callback or cached installed/permission evidence. */
    internal fun finalCommitIdentity(target:OriginalPackageSessionStage,
        ready:OriginalPackageSessionStage.Prepared,fresh:OriginalPackageSessionStage.FreshReadback,
        worker:OriginalUpdateProcessSession.Worker,taken:AndroidOriginalCommitStatusSender.Taken):Boolean {
        if(!gate.get()||stagedTarget!==target||stagedReceipt!==ready||
            finalCommitWorker!==worker||finalCommitFresh!==fresh||finalCommitSender!==taken||
            !taken.stillCurrent(worker)||commitBinding?.exactCommitWorker(worker)!=true)return false
        val witness=retiredStageWitness?:return false
        val source=stagedSource?:return false
        val accepted=stagedAccepted?:return false
        if(witness.stagedReadback!==fresh||witness.retirement!==retiredSource||
            witness.retirement.prepared!==stagedInstall||accepted.download!==ticket||
            Build.VERSION.SDK_INT!=34||app.packageName!=PACKAGE)return false
        checkpoint();worker.checkpoint()
        if(!canRequestInstallsChecked()||
            installed()!=witness.installed||
            stage.physicalDisposition(source)!=OriginalPrivateApkStage.PhysicalDisposition.Cleared)return false
        checkpoint();worker.checkpoint()
        return taken.stillCurrent(worker)&&commitBinding?.exactCommitWorker(worker)==true
    }

    /** Dormant actual native request. No historical detached second digest
     * is admitted. Consume exact C1 and durable same-Lease CommitAttempted
     * receipt, take exact private sender, then perform second independent
     * staged readback INSIDE this same gate and bound Worker. */
    internal suspend fun requestRetiredCommit(current:SourceRetirement,
        consent:OriginalArchiveEligibilityOwner.CommitConsent,
        lease:AndroidOriginalInstallFenceStore.Lease,
        receipt:AndroidOriginalInstallFenceStore.Receipt,
        worker:OriginalUpdateProcessSession.Worker,
        sender:AndroidOriginalCommitStatusSender):OriginalPackageSessionStage.CommitResult {
        val refused=OriginalPackageSessionStage.CommitResult.NotAdmitted
        if(!gate.compareAndSet(false,true))return refused
        try {
            if(worker.kind!=OriginalUpdateProcessSession.Kind.Operation||
                commitBinding?.exactCommitWorker(worker)!=true)return refused
            val accepted=stagedAccepted?:return refused
            val target=stagedTarget?:return refused
            val ready=stagedReceipt?:return refused
            val source=stagedSource?:return refused
            if(finalCommitAttempted||retiredStageWitness!=null||!retiredStageAttempt.isUnused()||
                retiredSource!==current||stagedInstall!==current.prepared||
                current.stagedReadback.prepared!==ready||accepted.download!==ticket||
                Build.VERSION.SDK_INT!=34||app.packageName!=PACKAGE)return refused
            finalCommitAttempted=true
            checkpoint();worker.checkpoint()
            if(!canRequestInstallsChecked())return refused
            checkpoint();worker.checkpoint()
            val actual=installed()?:return refused
            if(actual!=current.verified.installed||current.verified.archive!=accepted.archive||
                current.verified.file!=accepted.file||
                stage.physicalDisposition(source)!=OriginalPrivateApkStage.PhysicalDisposition.Cleared)return refused
            val known=stagedKnownReceipt?:return refused
            val knownHeld=known.observation as? OriginalInstallFenceWire.Observation.Held ?:return refused
            if(known.owner!==lease||knownHeld.stage!=OriginalInstallFenceWire.Stage.Known||
                knownHeld.known?.sessionId!=ready.sessionId)return refused
            val held=receipt.observation as? OriginalInstallFenceWire.Observation.Held ?:return refused
            val claim=OriginalInstallFenceWire.Claim(held.claim.token,
                actual.versionName?:return refused,actual.versionCode?:return refused,
                accepted.archive.versionName?:return refused,accepted.archive.versionCode?:return refused,
                accepted.file.length?:return refused,accepted.file.sha256?:return refused)
            if(held.stage!=OriginalInstallFenceWire.Stage.CommitAttempted||held.claim!=claim||knownHeld.claim!=claim||
                held.known?.sessionId!=ready.sessionId||claim.size!=ready.bytes||claim.sha256!=ready.sha256)return refused
            val address=OriginalInstallCallbackParser.Address.create(app.packageName,ready.sessionId,claim.token)
                ?:return refused
            val status=stagedStatusAdmission?:return refused
            if(!sender.boundAdmission(status)||!consent.claim(accepted))return refused
            if(!lease.consumeCommitAdmission(worker,receipt,claim,ready.sessionId))return refused
            checkpoint();worker.checkpoint()
            val taken=sender.take(address,worker)?:return refused
            checkpoint();worker.checkpoint()
            // Second fresh digest is NOT supplied by the caller; never reuse
            // earlier diagnostic/detached second readback. Attempt stays one-use.
            val witness=recheckRetiredSourceLocked(current)?:return refused
            if(witness.installed!=actual||commitBinding?.exactCommitWorker(worker)!=true)return refused
            finalCommitWorker=worker;finalCommitFresh=witness.stagedReadback;finalCommitSender=taken
            try {
                val result=target.requestCommit(ready,witness.stagedReadback,worker,taken)
                if(worker.hasCommitReservation())sender.recordRequestResult(taken,result)
                return result
            } finally {
                finalCommitWorker=null;finalCommitFresh=null;finalCommitSender=null
                if(worker.hasCommitReservation()) {
                    stagedInstall=null;stagedReceipt=null;stagedVerified=null;stagedStatusAdmission=null
                    retiredSource=null;retiredStageWitness=null
                    // Keep actual stage/allocation/preparation token for exact
                    // CommitRisk readback; never invent generic source cleanup.
                }
            }
        } finally { gate.set(false) }
    }

    /** Exact session first, then caller may explicitly discard exact APK receipt. */
    internal fun discardInstallSession(current: PreparedInstallSession): OriginalPackageSessionStage.Result =
        serialized(OriginalPackageSessionStage.Result.NotAdmitted) {
            if (stagedInstall !== current || stagedStatusAdmission?.worker?.hasStatusCapabilityRisk()==true ||
                stagedStatusAdmission?.worker?.hasCommitReservation()==true) OriginalPackageSessionStage.Result.NotAdmitted
            else {
                val target = stagedTarget
                val receipt = stagedReceipt
                stagedInstall = null
                stagedReceipt = null
                stagedVerified=null;stagedStatusAdmission=null
                retiredSource=null;retiredStageWitness=null
                // Keep exact target/allocation/preparation token and source
                // through actual discard; its terminal physical witness is
                // required by the independent aggregate cleanup actor.
                retiredStageAttempt=RetiredStageAttempt();sourceRetirementAttempted=false
                if (target == null || receipt == null) {
                    preparationUnconfirmed=true
                    onUnconfirmedCleanup()
                    OriginalPackageSessionStage.Result.Discarded(false)
                } else target.discard(receipt)
            }
        }

    private fun current(receipt: OriginalPrivateApkStage.Receipt): Boolean {
        if (receipt.download !== ticket || receipt.file.token !== ticket.fileToken) return false
        checkpoint()
        val observed=if(stageBlocksSource())stage.recheckRetained(receipt) else stage.recheck(receipt)
        val exact = (observed as? OriginalPrivateApkStage.Result.Ready)?.receipt === receipt
        checkpoint()
        return exact
    }

    private fun exactArchive(receipt: OriginalPrivateApkStage.Receipt, flags: Int): PackageInfo? =
        exactArchiveObservation(::stageBlocksSource,{current(receipt)},
            {observeRetainedArchive(stageBlocksSource(),
                {store.archiveInfo(ticket.fileToken,flags,checkpoint)},
                {store.retainedResourceUncertain(ticket.fileToken)},
                {if(!stage.markRetainedUnconfirmed(receipt))onUnconfirmedCleanup()})},
            {stage.discard(receipt);Unit})

    private fun signedArchive(receipt: OriginalPrivateApkStage.Receipt): SignedObservation? =
        exactArchive(receipt, signingFlags())?.let { signed(it) }

    private fun installed(): OriginalInstalledEvidence? = installedOriginal(app,checkpoint)

    private fun <T> serialized(denied: T, block: () -> T): T {
        if (!gate.compareAndSet(false,true)) return denied
        try { return block() } finally { gate.set(false) }
    }

    private inline fun <T> safe(block: () -> T?): T? =
        try { block() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

}
