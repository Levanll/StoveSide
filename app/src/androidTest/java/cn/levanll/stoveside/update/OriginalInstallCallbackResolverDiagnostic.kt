package cn.levanll.stoveside.update

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.UserHandle
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/**
 * One fresh original-debug API34 diagnostic of exact read-only system recipient
 * observations. No package list disclosure, visibility change, broadcast,
 * PendingIntent/Session/commit/Activity launch or real data.
 */
class OriginalInstallCallbackResolverDiagnostic {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private val context=instrumentation.targetContext
    private val args=InstrumentationRegistry.getArguments()
    private val source get()=File(context.applicationInfo.sourceDir)
    private fun arg(key:String):String=args.getString(key) ?: error("Missing fixture argument")
    private fun expectedBytes():Long {
        val raw=arg("appBytes")
        require(raw.matches(Regex("[1-9][0-9]{0,8}")))
        return raw.toLong().also { require(it in 1L..64L*1024*1024) }
    }
    private fun shaArg(key:String):String=arg(key).also { require(it.matches(Regex("[0-9a-f]{64}"))) }
    private fun digest(input:InputStream,bytes:Long):String {
        require(bytes in 1L..64L*1024*1024)
        val hash=MessageDigest.getInstance("SHA-256")
        input.use {
            var count=0L
            val buffer=ByteArray(8192)
            while (true) {
                val limit=minOf(buffer.size.toLong(),bytes-count+1L).toInt()
                val n=it.read(buffer,0,limit)
                if(n == -1) break
                require(n in 1..limit && n.toLong()<=bytes-count)
                hash.update(buffer,0,n);count+=n
            }
            assertEquals(bytes,count)
        }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private data class Identity(val packageName:String,val version:String,val code:Long,val uid:Int,
        val signer:String,val installPermission:Boolean?)

    @Suppress("DEPRECATION")
    private fun identity():Identity {
        val info=context.packageManager.getPackageInfo(context.packageName,
            AndroidOriginalArchiveInspector.signingFlags())
        val application=checkNotNull(info.applicationInfo)
        val signers=if(Build.VERSION.SDK_INT>=28) {
            val signing=checkNotNull(info.signingInfo)
            assertFalse(signing.hasMultipleSigners())
            signing.apkContentsSigners
        } else info.signatures
        val current=checkNotNull(signers)
        assertEquals(1,current.size)
        val cert=checkNotNull(current[0]).toByteArray()
        require(cert.size in 1..32768)
        val digest=MessageDigest.getInstance("SHA-256").digest(cert)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals(shaArg("debugCert"),digest)
        assertNotEquals("c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a",digest)
        val code=if(Build.VERSION.SDK_INT>=28) info.longVersionCode else info.versionCode.toLong()
        val allowed=if(Build.VERSION.SDK_INT>=26) context.packageManager.canRequestPackageInstalls() else null
        assertEquals("cn.levanll.stoveside.debug",info.packageName)
        assertEquals("1.0.10",info.versionName)
        assertEquals(11L,code)
        assertEquals(Process.myUid(),application.uid)
        assertTrue(application.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
        return Identity(info.packageName,checkNotNull(info.versionName),code,application.uid,digest,allowed)
    }

    private fun preflight():Identity {
        val api=arg("expectedApi").also { require(it=="34") }.toInt()
        assertEquals(api,Build.VERSION.SDK_INT)
        assertEquals("ranchu",Build.HARDWARE)
        assertEquals(arg("expectedHardware"),Build.HARDWARE)
        val model=if(api==34) "sdk_gphone64_x86_64" else "Android SDK built for x86_64"
        val fingerprint=if(api==34)
            "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys"
            else "Android/sdk_google_phone_x86_64/generic_x86_64:7.0/NYC/6696031:userdebug/dev-keys"
        assertEquals(model,Build.MODEL);assertEquals(model,arg("expectedModel"))
        assertEquals(fingerprint,Build.FINGERPRINT);assertEquals(fingerprint,arg("expectedFingerprint"))
        assertEquals("cn.levanll.stoveside.debug",context.packageName)
        assertEquals("cn.levanll.stoveside.debug.test",instrumentation.context.packageName)
        assertEquals(24,context.applicationInfo.minSdkVersion)
        assertEquals(34,context.applicationInfo.targetSdkVersion)
        assertTrue(AndroidOriginalArchiveInspector.knownOwnPackage(context))
        assertTrue(context.databaseList().isEmpty())
        assertEquals(expectedBytes(),source.length())
        assertEquals(shaArg("appSha256"),digest(FileInputStream(source),expectedBytes()))
        val before=identity()
        marker("IDENTITY")
        return before
    }

    private fun terminal(before:Identity) {
        assertEquals(before,identity()) // including read-only install permission state
        assertTrue(context.databaseList().isEmpty())
        assertEquals(expectedBytes(),source.length())
        assertEquals(shaArg("appSha256"),digest(FileInputStream(source),expectedBytes()))
        marker("TERMINAL_IDENTITY_PERMISSION_UNCHANGED")
    }

    private fun marker(value:String) {
        instrumentation.sendStatus(2,android.os.Bundle().apply { putString("original_install_callback_resolver_diagnostic",value) })
    }

    private val pm get()=context.packageManager
    private val action="android.content.pm.action.CONFIRM_INSTALL"
    private val targetId=12345
    private val token="0123456789abcdef0123456789abcdef"
    private val flags=PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY

    private enum class Count { ZERO,ONE,MULTIPLE,THROW }
    private data class Query(val count:Count,val only:android.content.pm.ResolveInfo?=null)
    private enum class Authority {
        NO_UNIQUE,NO_ACTIVITY_INFO,NOT_DEFAULT,BAD_COMPONENT,DISABLED_OR_NOT_EXPORTED,
        NO_APP_INFO,NOT_SYSTEM,BAD_UID_OR_USER,COMPONENT_PERMISSION_DENIED,
        INSTALL_PRIVILEGE_DENIED,FRESH_MISMATCH,OBSERVATION_THROW,EXACT
    }
    private data class Candidate(val component:ComponentName,val uid:Int,val user:UserHandle,val permission:String?)
    private data class Evidence(val status:Authority,val candidate:Candidate?=null)
    private enum class PairState { NOT_EVALUATED,MISMATCH,EXACT }
    private enum class Product { NOT_EVALUATED,PARSER_REFUSED,RESOLVER_REFUSED,RESOLVER_MISMATCH,
        RECHECK_REFUSED,NARROW_MISMATCH,NARROW_EXACT,OBSERVATION_THROW }

    @Suppress("DEPRECATION")
    private fun query(intent:Intent,queryFlags:Int):Query {
        return try {
            val results=pm.queryIntentActivities(intent,queryFlags)
            when(results.size) {
                0->Query(Count.ZERO)
                1->Query(Count.ONE,results[0])
                else->Query(Count.MULTIPLE) // never inspect raw list
            }
        } catch(e:CancellationException) {throw e}
        catch(_:Exception) {Query(Count.THROW)}
    }
    private fun system(info:ApplicationInfo)=info.flags and
        (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)!=0
    private fun currentUser(info:ApplicationInfo)=info.uid>0&&info.uid!=Process.myUid()&&
        UserHandle.getUserHandleForUid(info.uid)==Process.myUserHandle()
    private fun callerPermission(value:String?)=value.isNullOrEmpty()||
        context.checkSelfPermission(value)==PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun evidence(query:Query):Evidence {
        if(query.count!=Count.ONE)return Evidence(Authority.NO_UNIQUE)
        return try {
            val result=query.only?:return Evidence(Authority.NO_ACTIVITY_INFO)
            if(!result.isDefault)return Evidence(Authority.NOT_DEFAULT)
            val info=result.activityInfo?:return Evidence(Authority.NO_ACTIVITY_INFO)
            val pkg=info.packageName
            val name=info.name
            if(!OriginalInstallCallbackParser.packageName(pkg)||name.isNullOrEmpty()||name.length>512||pkg==context.packageName)
                return Evidence(Authority.BAD_COMPONENT)
            if(!info.enabled||!info.exported)return Evidence(Authority.DISABLED_OR_NOT_EXPORTED)
            val app=info.applicationInfo?:return Evidence(Authority.NO_APP_INFO)
            if(app.packageName!=pkg)return Evidence(Authority.BAD_COMPONENT)
            if(!app.enabled)return Evidence(Authority.DISABLED_OR_NOT_EXPORTED)
            if(!system(app))return Evidence(Authority.NOT_SYSTEM)
            if(!currentUser(app))return Evidence(Authority.BAD_UID_OR_USER)
            if(!callerPermission(info.permission))return Evidence(Authority.COMPONENT_PERMISSION_DENIED)
            if(pm.checkPermission(Manifest.permission.INSTALL_PACKAGES,pkg)!=PackageManager.PERMISSION_GRANTED)
                return Evidence(Authority.INSTALL_PRIVILEGE_DENIED)
            val component=ComponentName(pkg,name)
            val activity=pm.getActivityInfo(component,0)
            val fresh=pm.getApplicationInfo(pkg,0)
            val activityApp=activity.applicationInfo?:return Evidence(Authority.FRESH_MISMATCH)
            if(activity.packageName!=pkg||activity.name!=name||!activity.enabled||!activity.exported||
                activity.permission!=info.permission||!callerPermission(activity.permission)||
                activityApp.packageName!=pkg||activityApp.uid!=app.uid||!activityApp.enabled||!system(activityApp)||!currentUser(activityApp)||
                fresh.packageName!=pkg||fresh.uid!=app.uid||!fresh.enabled||!system(fresh)||!currentUser(fresh)||
                pm.checkPermission(Manifest.permission.INSTALL_PACKAGES,pkg)!=PackageManager.PERMISSION_GRANTED)
                return Evidence(Authority.FRESH_MISMATCH)
            Evidence(Authority.EXACT,Candidate(component,app.uid,UserHandle.getUserHandleForUid(app.uid),info.permission))
        } catch(e:CancellationException) {throw e}
        catch(_:Exception) {Evidence(Authority.OBSERVATION_THROW)}
    }

    private fun product(candidate:Candidate):Product {
        return try {
            val parser=OriginalInstallCallbackParser
            val address=checkNotNull(OriginalInstallCallbackParser.Address.create(context.packageName,targetId,token))
            val nested=Intent(action).setPackage(candidate.component.packageName)
                .putExtra(PackageInstaller.EXTRA_SESSION_ID,targetId)
            val incoming=address.baseIntent().putExtra(PackageInstaller.EXTRA_SESSION_ID,targetId)
                .putExtra(PackageInstaller.EXTRA_STATUS,PackageInstaller.STATUS_PENDING_USER_ACTION)
                .putExtra(Intent.EXTRA_INTENT,nested)
            val parsed=parser.decode(address,incoming) as? OriginalInstallCallbackParser.Observation.Pending
                ?:return Product.PARSER_REFUSED
            val resolver=AndroidOriginalInstallerRecipient(context)
            val observed=resolver.resolve(parsed.request)?:return Product.RESOLVER_REFUSED
            if(observed.component!=candidate.component||observed.uid!=candidate.uid||observed.user!=candidate.user||observed.permission!=candidate.permission)
                return Product.RESOLVER_MISMATCH
            val narrow=resolver.confirmationIntent(parsed.request,observed)?:return Product.RECHECK_REFUSED
            if(narrow.action!=action||narrow.component!=candidate.component||narrow.flags!=0||
                narrow.data!=null||narrow.type!=null||narrow.selector!=null||narrow.clipData!=null||narrow.sourceBounds!=null||
                narrow.`package`!=null||!narrow.categories.isNullOrEmpty()||
                narrow.extras?.keySet()!=setOf(PackageInstaller.EXTRA_SESSION_ID)||
                narrow.getIntExtra(PackageInstaller.EXTRA_SESSION_ID,0)!=targetId)return Product.NARROW_MISMATCH
            Product.NARROW_EXACT
        } catch(e:CancellationException) {throw e}
        catch(_:Exception) {Product.OBSERVATION_THROW}
    }

    @Test fun observeExactSystemRecipientPredicatesWithoutLaunch() {
        val before=preflight()
        fun confirm()=Intent(action)
        fun ordinary()=Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(
            Uri.parse("content://cn.levanll.stoveside.install-authority.invalid/base.apk"),
            "application/vnd.android.package-archive")
        val c=query(confirm(),flags)
        marker("CONFIRM_DEFAULT_"+c.count.name)
        val o=query(ordinary(),flags)
        marker("ORDINARY_DEFAULT_"+o.count.name)
        val ca=evidence(c);marker("CONFIRM_AUTHORITY_"+ca.status.name)
        val oa=evidence(o);marker("ORDINARY_AUTHORITY_"+oa.status.name)
        val left=ca.candidate;val right=oa.candidate
        val pair=if(left==null||right==null)PairState.NOT_EVALUATED
            else if(left.component.packageName==right.component.packageName&&left.uid==right.uid&&left.user==right.user)
                PairState.EXACT else PairState.MISMATCH
        marker("PAIR_"+pair.name)
        val product=if(pair==PairState.EXACT)product(checkNotNull(left)) else Product.NOT_EVALUATED
        marker("PRODUCT_"+product.name)
        // No recipient launch, visibility change, privileged action or list disclosure.
        terminal(before)
    }
}
