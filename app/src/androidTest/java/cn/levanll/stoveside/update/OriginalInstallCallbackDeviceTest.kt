package cn.levanll.stoveside.update

import android.Manifest
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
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

/**
 * Fresh hosted isolated original .debug package only. Synthetic Intent parsing
 * and actual read-only system resolver, no broadcast/PendingIntent/Session,
 * commit/Activity/network/permission mutation/real data or install.
 */
class OriginalInstallCallbackDeviceTest {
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
        instrumentation.sendStatus(2,android.os.Bundle().apply { putString("original_install_callback",value) })
    }

    /** Direct synthetic parcelable value: parser must never dispatch its equals. */
    private class EqualsTrap:android.os.Parcelable {
        var calls=0
            private set
        override fun equals(other:Any?):Boolean {
            calls++
            throw AssertionError("synthetic arbitrary equals invoked")
        }
        override fun hashCode():Int=17
        override fun describeContents():Int=0
        override fun writeToParcel(dest:android.os.Parcel,flags:Int) {}
        companion object {
            @JvmField val CREATOR:android.os.Parcelable.Creator<EqualsTrap> =
                object:android.os.Parcelable.Creator<EqualsTrap> {
                    override fun createFromParcel(source:android.os.Parcel)=EqualsTrap()
                    override fun newArray(size:Int):Array<EqualsTrap?> = arrayOfNulls(size)
                }
        }
    }

    private val parser=OriginalInstallCallbackParser
    private val token="0123456789abcdef0123456789abcdef"
    private val sessionId=12345
    private val action="android.content.pm.action.CONFIRM_INSTALL"
    private val syntheticRecipient="cn.example.synthetic.installer"
    private fun address(tokenValue:String=token)=checkNotNull(
        OriginalInstallCallbackParser.Address.create(context.packageName,sessionId,tokenValue))
    private fun nested(pkg:String=syntheticRecipient,id:Int=sessionId,actionValue:String=action)=
        Intent(actionValue).setPackage(pkg).putExtra(PackageInstaller.EXTRA_SESSION_ID,id)
    private fun pending(a:OriginalInstallCallbackParser.Address=address(),inner:Intent=nested()):Intent =
        a.baseIntent().putExtra(PackageInstaller.EXTRA_SESSION_ID,sessionId)
            .putExtra(PackageInstaller.EXTRA_STATUS,PackageInstaller.STATUS_PENDING_USER_ACTION)
            .putExtra(Intent.EXTRA_INTENT,inner)
    private fun terminalStatus(status:Int,a:OriginalInstallCallbackParser.Address=address()):Intent =
        a.baseIntent().putExtra(PackageInstaller.EXTRA_SESSION_ID,sessionId)
            .putExtra(PackageInstaller.EXTRA_STATUS,status)
            .putExtra(PackageInstaller.EXTRA_PACKAGE_NAME,context.packageName)
            .putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE,"synthetic bounded status")
            .putExtra("android.content.pm.extra.LEGACY_STATUS",0)

    @Test fun exactPendingAddressAndNestedSchemaNoEffects() {
        val before=preflight()
        check(parser.confirmAction(24)=="android.content.pm.action.CONFIRM_PERMISSIONS")
        check(parser.confirmAction(28)=="android.content.pm.action.CONFIRM_PERMISSIONS")
        check(parser.confirmAction(29)==action&&parser.confirmAction(34)==action)
        check(parser.confirmAction(23)==null&&parser.confirmAction(35)==null)
        check(OriginalInstallCallbackParser.Address.create("cn.example.bad",sessionId,token)==null)
        check(OriginalInstallCallbackParser.Address.create(context.packageName,0,token)==null)
        check(OriginalInstallCallbackParser.Address.create(context.packageName,sessionId,token.uppercase())==null)
        val a=address()
        val base=a.baseIntent()
        check(base.component==a.component&&base.action==a.action&&base.data==a.data&&base.extras==null&&
            base.flags==0&&base.clipData==null&&base.`package`==null)
        val decoded=parser.decode(a,pending(a)) as? OriginalInstallCallbackParser.Observation.Pending
            ?:error("exact synthetic pending refused")
        check(decoded.request.action==action&&decoded.request.recipientPackage==syntheticRecipient&&
            decoded.request.sessionId==sessionId)
        marker("EXACT_PENDING_SCHEMA_REDUCED")
        val invalid=listOf(
            pending(address("f".repeat(32))),
            pending(a).setAction("cn.example.wrong"),
            pending(a).setComponent(ComponentName(context.packageName,"cn.example.Wrong")),
            pending(a).setData(Uri.parse("stoveside-update-status://cn.example/wrong")),
            pending(a).setPackage(context.packageName),
            pending(a).setType("text/plain"),
            pending(a).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            pending(a).apply { clipData=ClipData.newPlainText("synthetic","not forwarded") },
            pending(a).putExtra(PackageInstaller.EXTRA_SESSION_ID,sessionId.toLong()),
            pending(a).putExtra(PackageInstaller.EXTRA_SESSION_ID,sessionId+1),
            pending(a).putExtra(PackageInstaller.EXTRA_STATUS,"-1"),
            pending(a).putExtra("synthetic_unknown",true),
            pending(a).putExtra(Intent.EXTRA_INTENT,"wrong type"),
            pending(a,nested(pkg=context.packageName)),
            pending(a,nested(id=sessionId+1)),
            pending(a,nested().putExtra(PackageInstaller.EXTRA_SESSION_ID,sessionId.toLong())),
            pending(a,nested(actionValue="android.content.pm.action.CONFIRM_PERMISSIONS")),
            pending(a,nested().setComponent(ComponentName(syntheticRecipient,"cn.example.Wrong"))),
            pending(a,nested().setData(Uri.parse("content://cn.example.invalid/forbidden"))),
            pending(a,nested().setType("text/plain")),
            pending(a,nested().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)),
            pending(a,nested().addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)),
            pending(a,nested().addCategory(Intent.CATEGORY_DEFAULT)),
            pending(a,nested().putExtra("synthetic_unknown","bad")),
            pending(a,nested().apply { clipData=ClipData.newPlainText("synthetic","not forwarded") }),
            pending(a,Intent(action).apply { selector=Intent("cn.example.selector") })
        )
        for((index,bad) in invalid.withIndex())assertNull("synthetic malformed index $index",parser.decode(a,bad))
        val trap=EqualsTrap()
        val trapNested=nested().putExtra(PackageInstaller.EXTRA_SESSION_ID,trap)
        @Suppress("DEPRECATION") val storedTrap=trapNested.extras?.get(PackageInstaller.EXTRA_SESSION_ID)
        assertSame(trap,storedTrap)
        assertNull(parser.decode(a,pending(a,trapNested)))
        assertEquals(0,trap.calls)
        marker("EXACT_PENDING_MALFORMED_ALL_REFUSED")
        terminal(before)
    }

    @Test fun terminalKnownStatusesAndBoundedExtrasOnly() {
        val before=preflight();val a=address()
        val statuses=listOf(
            PackageInstaller.STATUS_SUCCESS to OriginalInstallCallbackParser.Terminal.Success,
            PackageInstaller.STATUS_FAILURE to OriginalInstallCallbackParser.Terminal.Failure,
            PackageInstaller.STATUS_FAILURE_BLOCKED to OriginalInstallCallbackParser.Terminal.Blocked,
            PackageInstaller.STATUS_FAILURE_ABORTED to OriginalInstallCallbackParser.Terminal.Aborted,
            PackageInstaller.STATUS_FAILURE_INVALID to OriginalInstallCallbackParser.Terminal.Invalid,
            PackageInstaller.STATUS_FAILURE_CONFLICT to OriginalInstallCallbackParser.Terminal.Conflict,
            PackageInstaller.STATUS_FAILURE_STORAGE to OriginalInstallCallbackParser.Terminal.Storage,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE to OriginalInstallCallbackParser.Terminal.Incompatible,
            PackageInstaller.STATUS_FAILURE_TIMEOUT to OriginalInstallCallbackParser.Terminal.Timeout)
        for((status,expected) in statuses) {
            val result=parser.decode(a,terminalStatus(status,a)) as? OriginalInstallCallbackParser.Observation.Finished
            check(result?.status==expected)
        }
        check((parser.decode(a,terminalStatus(PackageInstaller.STATUS_FAILURE_STORAGE,a)
            .putExtra(PackageInstaller.EXTRA_STORAGE_PATH,"/synthetic/not-accessed"))
            as? OriginalInstallCallbackParser.Observation.Finished)?.status==OriginalInstallCallbackParser.Terminal.Storage)
        check((parser.decode(a,terminalStatus(PackageInstaller.STATUS_FAILURE_CONFLICT,a)
            .putExtra(PackageInstaller.EXTRA_OTHER_PACKAGE_NAME,syntheticRecipient))
            as? OriginalInstallCallbackParser.Observation.Finished)?.status==OriginalInstallCallbackParser.Terminal.Conflict)
        val invalid=listOf(
            terminalStatus(99,a),
            terminalStatus(PackageInstaller.STATUS_SUCCESS,a).apply { removeExtra(PackageInstaller.EXTRA_PACKAGE_NAME) },
            terminalStatus(PackageInstaller.STATUS_SUCCESS,a).putExtra(PackageInstaller.EXTRA_PACKAGE_NAME,"cn.example.bad"),
            terminalStatus(PackageInstaller.STATUS_SUCCESS,a).putExtra(PackageInstaller.EXTRA_PACKAGE_NAME,
                android.text.SpannableString(context.packageName) as CharSequence),
            terminalStatus(PackageInstaller.STATUS_SUCCESS,a).putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE,"x".repeat(2049)),
            terminalStatus(PackageInstaller.STATUS_SUCCESS,a).putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE,123),
            terminalStatus(PackageInstaller.STATUS_SUCCESS,a).putExtra("android.content.pm.extra.LEGACY_STATUS","0"),
            terminalStatus(PackageInstaller.STATUS_SUCCESS,a).putExtra(PackageInstaller.EXTRA_OTHER_PACKAGE_NAME,syntheticRecipient),
            terminalStatus(PackageInstaller.STATUS_SUCCESS,a).putExtra(PackageInstaller.EXTRA_STORAGE_PATH,"/synthetic"),
            terminalStatus(PackageInstaller.STATUS_FAILURE_STORAGE,a).putExtra(PackageInstaller.EXTRA_STORAGE_PATH,"x".repeat(1025)),
            terminalStatus(PackageInstaller.STATUS_FAILURE,a).putExtra(Intent.EXTRA_INTENT,nested()),
            terminalStatus(PackageInstaller.STATUS_FAILURE,a).putExtra("synthetic_unknown","bad")
        )
        for((index,bad) in invalid.withIndex())assertNull("synthetic terminal index $index",parser.decode(a,bad))
        val charSequence=terminalStatus(PackageInstaller.STATUS_SUCCESS,a).putExtra(
            PackageInstaller.EXTRA_PACKAGE_NAME,android.text.SpannableString(context.packageName) as CharSequence)
        @Suppress("DEPRECATION") val storedText=charSequence.extras?.get(PackageInstaller.EXTRA_PACKAGE_NAME)
        check(storedText is CharSequence&&storedText !is String)
        assertNull(parser.decode(a,charSequence))
        val trap=EqualsTrap()
        val trapFinal=terminalStatus(PackageInstaller.STATUS_SUCCESS,a).putExtra(PackageInstaller.EXTRA_PACKAGE_NAME,trap)
        @Suppress("DEPRECATION") val storedTrap=trapFinal.extras?.get(PackageInstaller.EXTRA_PACKAGE_NAME)
        assertSame(trap,storedTrap)
        assertNull(parser.decode(a,trapFinal))
        assertEquals(0,trap.calls)
        marker("TERMINAL_KNOWN_ENUMS_AND_MALFORMED_REFUSAL")
        terminal(before)
    }

    @Test fun matchedFilterRequiresExplicitDefaultAndExactAction() {
        val before=preflight()
        val correct=IntentFilter(action).apply { addCategory(Intent.CATEGORY_DEFAULT) }
        val wrong=IntentFilter("cn.example.wrong").apply { addCategory(Intent.CATEGORY_DEFAULT) }
        val withoutDefault=IntentFilter(action)
        assertFalse(OriginalInstallerMatchedFilter.accepts(null,action))
        assertFalse(OriginalInstallerMatchedFilter.accepts(correct,null))
        assertFalse(OriginalInstallerMatchedFilter.accepts(correct,""))
        assertFalse(OriginalInstallerMatchedFilter.accepts(wrong,action))
        assertFalse(OriginalInstallerMatchedFilter.accepts(withoutDefault,action))
        assertFalse(OriginalInstallerMatchedFilter.accepts(correct,Intent.ACTION_INSTALL_PACKAGE))
        assertTrue(OriginalInstallerMatchedFilter.accepts(correct,action))
        val ordinary=IntentFilter(Intent.ACTION_INSTALL_PACKAGE).apply { addCategory(Intent.CATEGORY_DEFAULT) }
        assertTrue(OriginalInstallerMatchedFilter.accepts(ordinary,Intent.ACTION_INSTALL_PACKAGE))
        assertFalse(OriginalInstallerMatchedFilter.accepts(ordinary,action))
        marker("ACTUAL_FILTER_MISSING_WRONG_AND_EXACT_POLICY")
        terminal(before)
    }

    @Suppress("DEPRECATION")
    @Test fun actualUniqueSystemRecipientAndNarrowExplicitIntentNeverLaunched() {
        val before=preflight()
        val pm=context.packageManager
        val flags=PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY or
            PackageManager.GET_RESOLVED_FILTER
        val found=pm.queryIntentActivities(Intent(action),flags)
        check(found.size==1)
        val confirmFilter=checkNotNull(found[0].filter)
        check(confirmFilter.hasCategory(Intent.CATEGORY_DEFAULT)&&confirmFilter.hasAction(action))
        fun independentlyExact(info:android.content.pm.ActivityInfo):ApplicationInfo {
            val app=checkNotNull(info.applicationInfo)
            check(OriginalInstallCallbackParser.packageName(info.packageName)&&
                info.packageName!=context.packageName&&!info.name.isNullOrEmpty()&&info.name.length<=512)
            fun system(current:ApplicationInfo):Boolean=current.enabled&&current.uid==app.uid&&
                current.uid>0&&current.uid!=Process.myUid()&&current.packageName==info.packageName&&
                current.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)!=0&&
                UserHandle.getUserHandleForUid(current.uid)==Process.myUserHandle()
            fun allowed(permission:String?)=permission.isNullOrEmpty()||
                context.checkSelfPermission(permission)==PackageManager.PERMISSION_GRANTED
            check(info.enabled&&info.exported&&system(app)&&allowed(info.permission))
            check(pm.checkPermission(Manifest.permission.INSTALL_PACKAGES,info.packageName)==PackageManager.PERMISSION_GRANTED)
            val again=pm.getActivityInfo(ComponentName(info.packageName,info.name),0)
            check(again.packageName==info.packageName&&again.name==info.name&&again.enabled&&again.exported&&
                again.permission==info.permission&&allowed(again.permission)&&system(checkNotNull(again.applicationInfo)))
            check(system(pm.getApplicationInfo(info.packageName,0))&&
                pm.checkPermission(Manifest.permission.INSTALL_PACKAGES,info.packageName)==PackageManager.PERMISSION_GRANTED)
            return app
        }
        val info=checkNotNull(found[0].activityInfo)
        val app=independentlyExact(info)
        val component=ComponentName(info.packageName,info.name)
        val ordinary=pm.queryIntentActivities(Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(
            Uri.parse("content://cn.levanll.stoveside.install-authority.invalid/base.apk"),
            "application/vnd.android.package-archive"),flags)
        check(ordinary.size==1)
        val ordinaryFilter=checkNotNull(ordinary[0].filter)
        check(ordinaryFilter.hasCategory(Intent.CATEGORY_DEFAULT)&&ordinaryFilter.hasAction(Intent.ACTION_INSTALL_PACKAGE))
        val ordinaryInfo=checkNotNull(ordinary[0].activityInfo)
        val ordinaryApp=independentlyExact(ordinaryInfo)
        check(ordinaryInfo.packageName==info.packageName&&ordinaryApp.uid==app.uid&&
            UserHandle.getUserHandleForUid(ordinaryApp.uid)==UserHandle.getUserHandleForUid(app.uid))
        marker("ACTUAL_MATCHED_FILTERS_DEFAULT_AND_EXACT_ACTIONS")
        val a=address()
        val parsed=parser.decode(a,pending(a,nested(pkg=info.packageName))) as? OriginalInstallCallbackParser.Observation.Pending
            ?:error("known actual system recipient schema refused")
        val resolver=AndroidOriginalInstallerRecipient(context)
        val recipient=checkNotNull(resolver.resolve(parsed.request))
        check(recipient.component==component&&recipient.uid==app.uid&&recipient.user==Process.myUserHandle()&&recipient.permission==info.permission)
        marker("ACTUAL_UNIQUE_PRIVILEGED_SYSTEM_RECIPIENT_EXACT")
        val explicit=checkNotNull(resolver.confirmationIntent(parsed.request,recipient))
        check(explicit.action==action&&explicit.component==component&&explicit.flags==0&&explicit.data==null&&
            explicit.type==null&&explicit.selector==null&&explicit.clipData==null&&explicit.sourceBounds==null&&explicit.`package`==null&&
            explicit.categories.isNullOrEmpty())
        check(explicit.extras?.keySet()==setOf(PackageInstaller.EXTRA_SESSION_ID)&&
            explicit.getIntExtra(PackageInstaller.EXTRA_SESSION_ID,0)==sessionId)
        val forged=AndroidOriginalInstallerRecipient.Recipient(component,app.uid+1,recipient.user,recipient.permission)
        check(resolver.confirmationIntent(parsed.request,forged)==null)
        check(resolver.resolve(OriginalInstallCallbackParser.PendingRequest(action,syntheticRecipient,sessionId))==null)
        check(resolver.resolve(OriginalInstallCallbackParser.PendingRequest("cn.example.wrong",info.packageName,sessionId))==null)
        // No startActivity, PendingIntent, actual installer callback or session.
        marker("NARROW_EXPLICIT_INTENT_RECHECKED_NOT_LAUNCHED")
        terminal(before)
    }
}
