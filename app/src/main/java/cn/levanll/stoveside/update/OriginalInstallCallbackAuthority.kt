package cn.levanll.stoveside.update

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import java.util.concurrent.CancellationException

/**
 * Inactive exact Android install status parser and positive system recipient
 * observation. No PendingIntent/receiver registration, commit, startActivity,
 * permission mutation, Session lookup, network or production caller.
 */
internal object OriginalInstallCallbackParser {
    private const val ORIGINAL="cn.levanll.stoveside"
    private const val DEBUG="cn.levanll.stoveside.debug"
    private const val RECEIVER="cn.levanll.stoveside.update.OriginalInstallStatusReceiver"
    private const val LEGACY_STATUS="android.content.pm.extra.LEGACY_STATUS"
    private const val MAX_STATUS_TEXT=2048
    private const val MAX_STORAGE_TEXT=1024
    private val packagePattern=Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")
    private val tokenPattern=Regex("[0-9a-f]{32}")
    private val URI_GRANTS=Intent.FLAG_GRANT_READ_URI_PERMISSION or
        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
        Intent.FLAG_GRANT_PREFIX_URI_PERMISSION

    /** Reviewed AOSP action literals, not hidden SDK constant references.
     * Actual platform recipient still independently required; OEM drift holds. */
    internal fun confirmAction(api:Int):String?=when(api) {
        in 24..28->"android.content.pm.action.CONFIRM_PERMISSIONS"
        in 29..34->"android.content.pm.action.CONFIRM_INSTALL"
        else->null
    }
    internal fun packageName(value:String?):Boolean =
        value!=null && value.length in 3..255 && packagePattern.matches(value)

    /** Expected exact private mutable capability address, not sender proof
     * by itself. Future issuer owns unique token and actual PendingIntent. */
    internal class Address private constructor(
        val ownPackage:String,val sessionId:Int,token:String,
    ) {
        val component=ComponentName(ownPackage,RECEIVER)
        val action="$ownPackage.ORIGINAL_UPDATE_STATUS_V1"
        val data:Uri=Uri.parse("stoveside-update-status://$ownPackage/$token")
        /** Inert Intent only; no OS call here. No mutable caller extras. */
        fun baseIntent():Intent=Intent(action).setComponent(component).setData(data)
        companion object {
            fun create(ownPackage:String,sessionId:Int,token:String):Address?=
                if(ownPackage in setOf(ORIGINAL,DEBUG)&&sessionId>0&&tokenPattern.matches(token))
                    Address(ownPackage,sessionId,token) else null
        }
    }

    internal class PendingRequest internal constructor(
        val action:String,val recipientPackage:String,val sessionId:Int,
    )
    internal enum class Terminal { Success,Failure,Blocked,Aborted,Invalid,Conflict,Storage,Incompatible,Timeout }
    internal sealed interface Observation {
        class Pending(val request:PendingRequest):Observation
        class Finished(val status:Terminal):Observation
    }

    private fun outerShape(address:Address,intent:Intent):Boolean =
        intent.component==address.component && intent.action==address.action && intent.data==address.data &&
            intent.`package`==null && intent.type==null && intent.selector==null &&
            intent.clipData==null && intent.sourceBounds==null && intent.categories.isNullOrEmpty() &&
            intent.flags and URI_GRANTS==0

    @Suppress("DEPRECATION")
    private fun exactExtra(bundle:android.os.Bundle,key:String):Any?=bundle.get(key)
    @Suppress("DEPRECATION")
    private fun nested(intent:Intent):Intent? =
        if(Build.VERSION.SDK_INT>=33)intent.getParcelableExtra(Intent.EXTRA_INTENT,Intent::class.java)
        else intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)

    /** Parse bounded exact closed status schema; never retain arbitrary Intent,
     * message, extra package or flags, and never infer a system installer. */
    internal fun decode(address:Address,intent:Intent):Observation? {
        try {
            val action=confirmAction(Build.VERSION.SDK_INT)?:return null
            if(!outerShape(address,intent))return null
            val extras=intent.extras?:return null
            if(extras.size() !in 2..7)return null
            val id=exactExtra(extras,PackageInstaller.EXTRA_SESSION_ID) as? Int ?:return null
            val status=exactExtra(extras,PackageInstaller.EXTRA_STATUS) as? Int ?:return null
            if(id!=address.sessionId)return null
            val keys=extras.keySet()
            val common=setOf(PackageInstaller.EXTRA_SESSION_ID,PackageInstaller.EXTRA_STATUS)
            if(status==PackageInstaller.STATUS_PENDING_USER_ACTION) {
                if(keys!=common+Intent.EXTRA_INTENT)return null
                val nested=nested(intent)?:return null
                val recipient=nested.`package`?:return null
                if(nested.action!=action || !packageName(recipient) || recipient==address.ownPackage ||
                    nested.component!=null || nested.selector!=null || nested.data!=null ||
                    nested.type!=null || nested.clipData!=null || nested.sourceBounds!=null ||
                    !nested.categories.isNullOrEmpty() || nested.flags!=0)return null
                val fields=nested.extras?:return null
                if(fields.size()!=1 || fields.keySet()!=setOf(PackageInstaller.EXTRA_SESSION_ID) ||
                    (exactExtra(fields,PackageInstaller.EXTRA_SESSION_ID) as? Int)!=id)return null
                return Observation.Pending(PendingRequest(action,recipient,id))
            }
            val terminal=when(status) {
                PackageInstaller.STATUS_SUCCESS->Terminal.Success
                PackageInstaller.STATUS_FAILURE->Terminal.Failure
                PackageInstaller.STATUS_FAILURE_BLOCKED->Terminal.Blocked
                PackageInstaller.STATUS_FAILURE_ABORTED->Terminal.Aborted
                PackageInstaller.STATUS_FAILURE_INVALID->Terminal.Invalid
                PackageInstaller.STATUS_FAILURE_CONFLICT->Terminal.Conflict
                PackageInstaller.STATUS_FAILURE_STORAGE->Terminal.Storage
                PackageInstaller.STATUS_FAILURE_INCOMPATIBLE->Terminal.Incompatible
                PackageInstaller.STATUS_FAILURE_TIMEOUT->if(Build.VERSION.SDK_INT>=34)Terminal.Timeout else return null
                else->return null // no streaming, preapproval or unknown state
            }
            val required=common+PackageInstaller.EXTRA_PACKAGE_NAME
            val allowed=required+setOf(PackageInstaller.EXTRA_STATUS_MESSAGE,LEGACY_STATUS,
                PackageInstaller.EXTRA_OTHER_PACKAGE_NAME,PackageInstaller.EXTRA_STORAGE_PATH)
            if(!keys.containsAll(required)||keys.any { it !in allowed })return null
            if((exactExtra(extras,PackageInstaller.EXTRA_PACKAGE_NAME) as? String)!=address.ownPackage)return null
            if(PackageInstaller.EXTRA_STATUS_MESSAGE in keys) {
                val message=exactExtra(extras,PackageInstaller.EXTRA_STATUS_MESSAGE) as? String ?:return null
                if(message.length>MAX_STATUS_TEXT)return null
            }
            if(LEGACY_STATUS in keys && exactExtra(extras,LEGACY_STATUS) !is Int)return null
            if(PackageInstaller.EXTRA_OTHER_PACKAGE_NAME in keys) {
                if(terminal==Terminal.Success || !packageName(
                    exactExtra(extras,PackageInstaller.EXTRA_OTHER_PACKAGE_NAME) as? String))return null
            }
            if(PackageInstaller.EXTRA_STORAGE_PATH in keys) {
                val ignored=exactExtra(extras,PackageInstaller.EXTRA_STORAGE_PATH) as? String ?:return null
                if(terminal!=Terminal.Storage || ignored.length>MAX_STORAGE_TEXT)return null
            }
            return Observation.Finished(terminal)
        } catch(e:CancellationException) {throw e}
        catch(_:Exception) {return null}
    }
}

/**
 * Actual read-only PackageManager recipient proof. The AOSP callback's package
 * string alone never authorizes launching a component. No implicit launch or
 * visibility bypass; unsupported/ambiguous/mismatching platform holds.
 */
internal object OriginalInstallerMatchedFilter {
    /**
     * Android14 ResolveInfo parcel does not transport isDefault. The server
     * MATCH_DEFAULT_ONLY query remains mandatory; independently require the
     * actual returned matched filter's explicit default category and action.
     * Never substitute an absent filter or infer permission from this witness.
     */
    internal fun accepts(filter:IntentFilter?,action:String?):Boolean =
        filter!=null&&!action.isNullOrEmpty()&&filter.hasCategory(Intent.CATEGORY_DEFAULT)&&filter.hasAction(action)
}

internal class AndroidOriginalInstallerRecipient(context:Context) {
    private val app=context.applicationContext
    private val pm=app.packageManager
    private val flags=PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY or
        PackageManager.GET_RESOLVED_FILTER

    internal class Recipient internal constructor(
        val component:ComponentName,val uid:Int,val user:UserHandle,
        internal val permission:String?,
    ) {
        internal fun same(other:Recipient)=component==other.component&&uid==other.uid&&
            user==other.user&&permission==other.permission
    }

    private fun system(appInfo:ApplicationInfo):Boolean =
        appInfo.enabled && appInfo.uid>0 && appInfo.uid!=Process.myUid() &&
            appInfo.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)!=0 &&
            UserHandle.getUserHandleForUid(appInfo.uid)==Process.myUserHandle()

    private fun permission(value:String?):Boolean =
        value==null || value.isEmpty() || app.checkSelfPermission(value)==PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun exactActivity(info:ActivityInfo):Recipient? {
        val pkg=info.packageName
        val name=info.name
        if(!OriginalInstallCallbackParser.packageName(pkg)||pkg==app.packageName||
            name.isNullOrEmpty()||name.length>512||!info.enabled||!info.exported||
            !permission(info.permission))return null
        val application=info.applicationInfo?:return null
        if(application.packageName!=pkg||!system(application)||
            pm.checkPermission(Manifest.permission.INSTALL_PACKAGES,pkg)!=PackageManager.PERMISSION_GRANTED)return null
        val component=ComponentName(pkg,name)
        val again=pm.getActivityInfo(component,0)
        val current=pm.getApplicationInfo(pkg,0)
        val againApp=again.applicationInfo?:return null
        if(again.packageName!=pkg||again.name!=name||!again.enabled||!again.exported||
            again.permission!=info.permission||againApp.packageName!=pkg||againApp.uid!=application.uid||!system(againApp)||
            current.packageName!=pkg||current.uid!=application.uid||!system(current)||
            !permission(again.permission)||
            pm.checkPermission(Manifest.permission.INSTALL_PACKAGES,pkg)!=PackageManager.PERMISSION_GRANTED)return null
        return Recipient(component,application.uid,UserHandle.getUserHandleForUid(application.uid),info.permission)
    }

    @Suppress("DEPRECATION")
    private fun unique(intent:Intent):Recipient? {
        val found=pm.queryIntentActivities(intent,flags)
        if(found.size!=1)return null
        val only=found[0]
        if(!OriginalInstallerMatchedFilter.accepts(only.filter,intent.action))return null
        return exactActivity(only.activityInfo?:return null)
    }

    /** Positive exact current recipient + independently resolved ordinary
     * installer same authoritative package/UID/user. Inert content URI used
     * only as a resolver query; never opened, granted or launched. */
    internal fun resolve(request:OriginalInstallCallbackParser.PendingRequest):Recipient? {
        try {
            if(!AndroidOriginalArchiveInspector.knownOwnPackage(app)||
                app.applicationInfo.uid!=Process.myUid()||request.sessionId<=0||
                request.action!=OriginalInstallCallbackParser.confirmAction(Build.VERSION.SDK_INT)||
                !OriginalInstallCallbackParser.packageName(request.recipientPackage))return null
            val candidate=unique(Intent(request.action))?:return null
            if(candidate.component.packageName!=request.recipientPackage)return null
            val ordinary=unique(Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(
                Uri.parse("content://cn.levanll.stoveside.install-authority.invalid/base.apk"),
                "application/vnd.android.package-archive"))?:return null
            if(ordinary.component.packageName!=candidate.component.packageName||
                ordinary.uid!=candidate.uid||ordinary.user!=candidate.user)return null
            return candidate
        } catch(e:CancellationException) {throw e}
        catch(_:Exception) {return null}
    }

    /** Fresh resolver recheck and new narrow explicit Intent only. Future
     * current resumed owner must separately consume one-use user action after
     * actual commit worker drain; this method never starts an Activity. */
    internal fun confirmationIntent(request:OriginalInstallCallbackParser.PendingRequest,expected:Recipient):Intent? {
        val actual=resolve(request)?:return null
        if(!expected.same(actual))return null
        return Intent(request.action).setComponent(actual.component)
            .putExtra(PackageInstaller.EXTRA_SESSION_ID,request.sessionId)
    }
}


/** Exact current official system Settings recipient for one explicit
 * unknown-source permission navigation. No permission mutation or launch. */
internal object OriginalPermissionSettingsRecipient {
    private const val PACKAGE="cn.levanll.stoveside"
    internal data class Recipient(val component:ComponentName,val uid:Int,val user:UserHandle,val permission:String?) {
        fun intent():Intent=Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.fromParts("package",PACKAGE,null)).setComponent(component)
    }
    private val activityPattern=Regex("""[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_$]*)+""")
    private fun system(app:ApplicationInfo):Boolean =
        app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)!=0
    private fun permitted(app:Context,value:String?):Boolean =
        value==null||(value.length in 1..512&&app.packageManager.checkPermission(value,app.packageName)==PackageManager.PERMISSION_GRANTED)

    private fun exact(app:Context,info:ActivityInfo):Recipient? {
        val p=info.packageName;val n=info.name;val application=info.applicationInfo?:return null
        if(!info.exported||!info.enabled||!application.enabled||
            !OriginalInstallCallbackParser.packageName(p)||n.length !in 1..512||!n.matches(activityPattern)||
            p!=application.packageName||p==app.packageName||application.uid<=0||
            application.uid==Process.myUid()||!system(application)||!permitted(app,info.permission)||
            UserHandle.getUserHandleForUid(application.uid)!=Process.myUserHandle())return null
        return Recipient(ComponentName(p,n),application.uid,UserHandle.getUserHandleForUid(application.uid),info.permission)
    }

    internal fun acceptsFilter(filter:IntentFilter?,action:String,packageData:Boolean):Boolean =
        filter!=null&&filter.hasAction(action)&&filter.hasCategory(Intent.CATEGORY_DEFAULT)&&
            filter.countDataTypes()==0&&
            (if(packageData)filter.countDataSchemes()==1&&filter.getDataScheme(0)=="package"
             else filter.countDataSchemes()==0)

    @Suppress("DEPRECATION")
    private fun unique(app:Context,intent:Intent,packageData:Boolean):Recipient? {
        val pm=app.packageManager
        val flags=PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY or PackageManager.GET_RESOLVED_FILTER
        val found=pm.queryIntentActivities(intent,flags)
        if(found.size!=1)return null
        val result=found[0]
        if(!acceptsFilter(result.filter,intent.action?:return null,packageData))return null
        val target=exact(app,result.activityInfo?:return null)?:return null
        if(exact(app,pm.getActivityInfo(target.component,0))!=target)return null
        val current=pm.getApplicationInfo(target.component.packageName,0)
        if(!current.enabled||!system(current)||current.packageName!=target.component.packageName||
            current.uid!=target.uid||UserHandle.getUserHandleForUid(current.uid)!=target.user)return null
        return target
    }

    internal fun resolve(context:Context):Recipient? = try {
        val app=context.applicationContext
        if(Build.VERSION.SDK_INT!=34||app.packageName!=PACKAGE||
            app.applicationInfo.uid!=Process.myUid()||!AndroidOriginalArchiveInspector.knownOwnPackage(app))null else {
            val target=unique(app,Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.fromParts("package",PACKAGE,null)),true)
            val ordinary=unique(app,Intent(Settings.ACTION_SETTINGS),false)
            if(target==null||ordinary==null)null else target.takeIf {
                it.component.packageName==ordinary.component.packageName&&it.uid==ordinary.uid&&it.user==ordinary.user
            }
        }
    } catch(e:CancellationException){throw e}
    catch(_:Exception){null}
}
