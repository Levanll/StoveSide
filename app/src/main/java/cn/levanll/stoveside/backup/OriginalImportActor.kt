package cn.levanll.stoveside.backup

import android.os.Looper
import android.net.Uri
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.ui.StoveViewModel

/**
 * Inactive exact current Settings route and confirmed document handoff.
 * Final AppRoot/Settings cutover supplies the real active route; until then
 * no route registers and original read preflight refuses all-writer proof.
 */
internal object OriginalImportActor {
    private val routeStamp=Any()
    class Route internal constructor(private val stamp: Any, internal val app: StoveApp,
        internal val vm: StoveViewModel) {
        internal fun belongsTo(expected: Any)=stamp===expected
    }
    class Claim internal constructor(internal val route: Route)
    private data class HeldClaim(val claim: Claim,val handoff: BackupDocumentReviewGate.Handoff)
    @Volatile private var active: Route?=null
    @Volatile private var claimed: HeldClaim?=null

    internal fun enterRoute(vm: StoveViewModel): Route? {
        check(Looper.myLooper()===Looper.getMainLooper())
        val app=StoveApp.instance
        if(active!=null || vm.getApplication<android.app.Application>()!==app) return null
        return Route(routeStamp,app,vm).also { active=it }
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
        active===route && route.belongsTo(routeStamp) && route.app===StoveApp.instance &&
            route.vm.getApplication<android.app.Application>()===route.app

    internal fun beginPicker(route: Route): BackupDocumentReviewGate.Picker? {
        check(Looper.myLooper()===Looper.getMainLooper())
        return if(routeCurrent(route) && claimed==null) OriginalBackupSafReview.begin(route) else null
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
        return routeCurrent(route) && OriginalBackupSafReview.confirm(route,picker,choice)
    }

    internal fun claim(route: Route,picker: BackupDocumentReviewGate.Picker): Claim? {
        check(Looper.myLooper()===Looper.getMainLooper())
        if(!routeCurrent(route) || claimed!=null) return null
        val handoff=OriginalBackupSafReview.claimConfirmed(route,picker) ?: return null
        return Claim(route).also { claimed=HeldClaim(it,handoff) }
    }

    internal fun currentClaim(claim: Claim): Boolean {
        val held=claimed ?: return false
        return held.claim===claim && routeCurrent(claim.route) && OriginalBackupSafReview.isHandedOff(held.handoff)
    }
}
