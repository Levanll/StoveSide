package cn.levanll.stoveside.backup

import android.os.Looper
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import cn.levanll.stoveside.i18n.I18n
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.ui.StoveViewModel

/**
 * Inactive exact current Settings route and confirmed document handoff.
 * Final AppRoot/Settings cutover supplies the real active route; until then
 * no route registers and original read preflight refuses all-writer proof.
 */
internal object OriginalImportActor {
    private val rootStamp=Any()
    private val routeStamp=Any()
    class Root internal constructor(private val stamp: Any, internal val app: StoveApp,
        internal val vm: StoveViewModel,internal val activity:ComponentActivity) {
        internal fun belongsTo(expected:Any)=stamp===expected
    }
    class Route internal constructor(private val stamp: Any, internal val root: Root) {
        internal val app get()=root.app
        internal val vm get()=root.vm
        internal fun belongsTo(expected: Any)=stamp===expected
    }
    class Claim internal constructor(internal val route: Route)
    private data class HeldClaim(val claim: Claim,val handoff: BackupDocumentReviewGate.Handoff,
        var publication:LanguagePublication?=null,var publishedReceipt:BackupImportAdmission.TrustedLanguageReceipt?=null,
        var publicationLease:BackupRuntimeBridge.OriginalProcessOwner?=null,
        var publicationReceipt:BackupImportAdmission.TrustedLanguageReceipt?=null)
    class LanguagePublication internal constructor(private val stamp:Any,internal val lang:String) {
        internal fun belongsTo(expected:Any)=stamp===expected
    }
    private val publicationStamp=Any()
    private val scope by lazy(LazyThreadSafetyMode.NONE){CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)}
    private val _status=MutableStateFlow<BackupDocumentReviewGate.PhysicalStatus?>(null)
    val status=_status.asStateFlow()
    private val _busy=MutableStateFlow(false)
    val busy=_busy.asStateFlow()
    @Volatile private var activeRoot: Root?=null
    @Volatile private var active: Route?=null
    @Volatile private var claimed: HeldClaim?=null

    internal fun enterRoot(vm: StoveViewModel,activity:ComponentActivity): Root? {
        check(Looper.myLooper()===Looper.getMainLooper())
        val app=StoveApp.instance
        if(activeRoot!=null || vm.getApplication<android.app.Application>()!==app || activity.application!==app || activity.isDestroyed) return null
        return Root(rootStamp,app,vm,activity).also { activeRoot=it }
    }

    internal fun leaveRoot(root:Root) {
        check(Looper.myLooper()===Looper.getMainLooper())
        if(activeRoot!==root) return
        active?.let(::leaveRoute)
        activeRoot=null
    }

    private fun rootCurrent(root:Root):Boolean =
        activeRoot===root && root.belongsTo(rootStamp) && root.app===StoveApp.instance &&
            root.vm.getApplication<android.app.Application>()===root.app && root.activity.application===root.app && !root.activity.isDestroyed

    internal fun enterRoute(root: Root): Route? {
        check(Looper.myLooper()===Looper.getMainLooper())
        if(active!=null || !rootCurrent(root)) return null
        return Route(routeStamp,root).also { active=it }
    }

    internal fun leaveRoute(route: Route) {
        check(Looper.myLooper()===Looper.getMainLooper())
        if(active===route) {
            // Synchronously invalidate exactly this route's pending picker.
            // Gate retains any already claimed physical handoff.
            OriginalBackupSafReview.cancelRoute(route)
            active=null
        }
        // A claimed worker is not owned by the departed Activity/route.
        // Final physical actor will resolve exact process + Stage B drain.
    }

    internal fun routeCurrent(route: Route): Boolean =
        active===route && route.belongsTo(routeStamp) && rootCurrent(route.root)

    internal fun routeResumed(route:Route):Boolean = routeCurrent(route) &&
        route.root.activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    /** Synchronous preclaim retirement before a tab change, including tab ABA. */
    internal fun leaveSettingsBeforeNavigation(root:Root) {
        check(Looper.myLooper()===Looper.getMainLooper())
        if(rootCurrent(root)) active?.takeIf { it.root===root }?.let(::leaveRoute)
    }

    internal fun beginPicker(route: Route): BackupDocumentReviewGate.Picker? {
        check(Looper.myLooper()===Looper.getMainLooper())
        if(route.app.backupRuntime.updateAdmissionHeld())return null
        return if(routeResumed(route) && claimed==null) OriginalBackupSafReview.begin(route) else null
    }

    internal suspend fun result(route: Route,picker: BackupDocumentReviewGate.Picker,uri: Uri?): BackupDocumentReviewGate.Result {
        check(Looper.myLooper()===Looper.getMainLooper())
        if(!routeCurrent(route)) return BackupDocumentReviewGate.Result.Stale
        val reviewed=OriginalBackupSafReview.result(route,picker,uri)
        return if(routeCurrent(route)) reviewed else BackupDocumentReviewGate.Result.Stale
    }

    internal fun cancelPicker(route: Route,picker: BackupDocumentReviewGate.Picker) {
        check(Looper.myLooper()===Looper.getMainLooper())
        if(routeCurrent(route)) OriginalBackupSafReview.cancel(route,picker)
    }

    internal fun confirm(route: Route,picker: BackupDocumentReviewGate.Picker,choice: BackupImportAdmission.Choice): Boolean {
        check(Looper.myLooper()===Looper.getMainLooper())
        if(route.app.backupRuntime.updateAdmissionHeld())return false
        return routeResumed(route) && OriginalBackupSafReview.confirm(route,picker,choice)
    }

    internal fun claim(route: Route,picker: BackupDocumentReviewGate.Picker): Claim? {
        check(Looper.myLooper()===Looper.getMainLooper())
        if(route.app.backupRuntime.updateAdmissionHeld())return null
        if(!routeResumed(route) || claimed!=null) return null
        val handoff=OriginalBackupSafReview.claimConfirmed(route,picker) ?: return null
        return Claim(route).also { claimed=HeldClaim(it,handoff) }
    }

    internal fun currentClaim(claim: Claim): Boolean {
        val held=claimed ?: return false
        return held.claim===claim && routeCurrent(claim.route) && OriginalBackupSafReview.isHandedOff(held.handoff)
    }

    /** After claim, Settings-tab disposal does not revoke the actual root VM. */
    internal fun workerClaimCurrent(claim:Claim):Boolean {
        val held=claimed ?: return false
        return held.claim===claim && rootCurrent(claim.route.root) && OriginalBackupSafReview.isHandedOff(held.handoff)
    }
    internal fun exactCommitFor(claim:Claim,permit:BackupImportAdmission.CommitPermit):Boolean {
        val held=claimed ?: return false
        return held.claim===claim && workerClaimCurrent(claim) &&
            OriginalBackupSafReview.exactCommitFor(held.handoff,permit)
    }
    internal fun exactStageFor(claim:Claim,admission:BackupImportAdmission,owner:BackupImportAdmission.Owner,
        permit:BackupImportAdmission.CommitPermit):Boolean {
        val held=claimed ?: return false
        return held.claim===claim && workerClaimCurrent(claim) &&
            OriginalBackupSafReview.exactStageFor(held.handoff,admission,owner,permit)
    }
    internal fun exactHandoffFor(claim:Claim,handoff:BackupDocumentReviewGate.Handoff,requireRoot:Boolean=true):Boolean {
        val held=claimed ?: return false
        return held.claim===claim && held.handoff===handoff && OriginalBackupSafReview.isHandedOff(handoff) &&
            (!requireRoot || workerClaimCurrent(claim))
    }
    internal fun exactLanguageFor(claim:Claim,permit:BackupImportAdmission.LanguagePermit,
        attempt:BackupImportAdmission.LanguageAttempt):Boolean {
        val held=claimed ?: return false
        return held.claim===claim && workerClaimCurrent(claim) &&
            OriginalBackupSafReview.exactLanguageFor(held.handoff,permit,attempt)
    }
    internal fun exactTerminalFor(claim:Claim,seal:BackupDocumentReviewGate.TerminalSeal):Boolean {
        val held=claimed ?: return false
        return held.claim===claim && OriginalBackupSafReview.exactTerminal(held.handoff,seal)
    }

    internal fun publishImportedLanguage(lease:BackupRuntimeBridge.OriginalProcessOwner,
        receipt:BackupImportAdmission.TrustedLanguageReceipt,adapter:BackupRoomReplacement):Boolean {
        check(Looper.myLooper()===Looper.getMainLooper())
        val held=claimed ?: return false
        if(held.claim!==lease.observation.claim || !workerClaimCurrent(held.claim) ||
            held.publication!=null || held.publishedReceipt!=null ||
            !held.claim.route.app.backupRuntime.originalImportStillOwned(lease) ||
            !OriginalBackupSafReview.exactLanguageReceipt(held.handoff,receipt)) return false
        val publication=LanguagePublication(publicationStamp,receipt.after.effectiveLang)
        held.publication=publication
        held.publicationLease=lease
        held.publicationReceipt=receipt
        val published=I18n.publishImportedVerified(publication)
        if(!published || held.publication!=null) return false
        held.publishedReceipt=receipt
        return adapter.updateOriginalLanguage(lease,receipt)
    }

    internal fun consumeLanguagePublication(publication:LanguagePublication):String? {
        check(Looper.myLooper()===Looper.getMainLooper())
        val held=claimed ?: return null
        val lease=held.publicationLease ?: return null
        val receipt=held.publicationReceipt ?: return null
        if(held.publication!==publication || !publication.belongsTo(publicationStamp) ||
            !workerClaimCurrent(held.claim) || !held.claim.route.app.backupRuntime.originalImportStillOwned(lease) ||
            !OriginalBackupSafReview.exactLanguageReceipt(held.handoff,receipt)) return null
        held.publication=null
        held.publicationLease=null
        held.publicationReceipt=null
        return publication.lang
    }
    internal fun languagePublished(lease:BackupRuntimeBridge.OriginalProcessOwner,
        receipt:BackupImportAdmission.TrustedLanguageReceipt):Boolean {
        val held=claimed ?: return false
        return held.claim===lease.observation.claim && held.publishedReceipt===receipt
    }

    /** The final UI calls this only after exact route review/second consent. */
    internal fun start(route:Route,picker:BackupDocumentReviewGate.Picker):Job? {
        check(Looper.myLooper()===Looper.getMainLooper())
        val claim=claim(route,picker) ?: return null
        val held=checkNotNull(claimed)
        _status.value=null
        _busy.value=true
        return scope.launch {
            var reported=BackupDocumentReviewGate.PhysicalStatus.UNCONFIRMED
            try {
                val observed=OriginalRoomBinding.capturePreflight(claim)
                if(observed==null) {
                    if(OriginalBackupSafReview.abortBeforeProcess(held.handoff,claim)) {
                        check(claimed===held); claimed=null
                        reported=BackupDocumentReviewGate.PhysicalStatus.NOT_IMPORTED
                    }
                    return@launch
                }
                val bridge=route.app.backupRuntime
                val lease=bridge.claimOriginalImport(observed)
                if(lease==null) {
                    if(bridge.noOriginalImportClaim() && OriginalBackupSafReview.abortBeforeProcess(held.handoff,claim)) {
                        check(claimed===held); claimed=null
                        reported=BackupDocumentReviewGate.PhysicalStatus.NOT_IMPORTED
                    }
                    return@launch
                }
                val adapter=observed.binding.openReplacement(lease)
                val physical=if(adapter==null) OriginalBackupSafReview.abortAfterProcessBeforePhysical(held.handoff,lease)
                    ?: BackupDocumentReviewGate.PhysicalResult.Hold(BackupDocumentReviewGate.PhysicalStatus.UNCONFIRMED)
                    else OriginalBackupSafReview.runPhysical(held.handoff,lease,adapter)
                when(physical) {
                    is BackupDocumentReviewGate.PhysicalResult.Hold -> reported=physical.status
                    is BackupDocumentReviewGate.PhysicalResult.Terminal -> {
                        val replacement=physical.seal.kind==BackupDocumentReviewGate.TerminalKind.TARGET
                        val restored=physical.seal.kind==BackupDocumentReviewGate.TerminalKind.PRIOR
                        if((replacement || restored) && !route.root.vm.refreshAfterImport(lease,replacement)) {
                            if(replacement) reported=BackupDocumentReviewGate.PhysicalStatus.DATA_COMMITTED_LANGUAGE_UNCONFIRMED
                            return@launch
                        }
                        val released=bridge.finishOriginalProcess(lease,physical.seal)
                        if(released!=null && OriginalBackupSafReview.clearTerminal(held.handoff,physical.seal,released)) {
                            check(claimed===held); claimed=null
                            reported=physical.status
                        } else if(physical.seal.kind==BackupDocumentReviewGate.TerminalKind.TARGET)
                            reported=BackupDocumentReviewGate.PhysicalStatus.DATA_COMMITTED_LANGUAGE_UNCONFIRMED
                    }
                }
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { /* unknown phase remains held; no fallback */ }
            finally { _status.value=reported; _busy.value=claimed!=null }
        }
    }
}
