package cn.levanll.stoveside.backup

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.room.withTransaction
import cn.levanll.stoveside.BuildConfig
import cn.levanll.stoveside.MainActivity
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.service.AlarmAck
import cn.levanll.stoveside.service.AlarmDismissAuthority
import cn.levanll.stoveside.service.AlarmPrefs
import cn.levanll.stoveside.service.AlarmService
import cn.levanll.stoveside.service.Notifier
import cn.levanll.stoveside.ui.AlarmPrompt
import cn.levanll.stoveside.ui.CatalogActionResult
import cn.levanll.stoveside.ui.NoteSaveResult
import cn.levanll.stoveside.update.AndroidOriginalArchiveInspector
import cn.levanll.stoveside.update.AndroidOriginalInstallFenceStore
import cn.levanll.stoveside.ui.StepPauseResult
import cn.levanll.stoveside.ui.StoveViewModel
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser

/** Fresh API34 debug-only synthetic route, bridge and actual Android Job/Handler QA.
 * No native installer positive, original release signer, production marker mutation or user data.
 * Any UpdateOwner used directly by the fixture is explicitly synthetic. */
@RunWith(AndroidJUnit4::class)
class OriginalUpdaterArbitrationDeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val app = ins.targetContext.applicationContext as StoveApp
    private val device = UiDevice.getInstance(ins)
    private val pkg = "cn.levanll.stoveside"
    private val db get() = StoveDatabase.get(app)
    private val dao get() = db.dao()
    private val archiveDir get() = File(app.noBackupFilesDir, "stoveside-snapshot-archives-v1")
    private val prefs get() = app.getSharedPreferences("stoveside_prefs", Context.MODE_PRIVATE)
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val docsPkgs = setOf("com.android.documentsui", "com.google.android.documentsui")

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun mark(s: String) {
        ins.sendStatus(2, Bundle().apply { putString("original_cutover", s) })
    }

    private fun <T> main(action: () -> T): T {
        val result = AtomicReference<Result<T>>()
        ins.runOnMainSync { result.set(runCatching(action)) }
        return checkNotNull(result.get()).getOrThrow()
    }

    private fun await(label: String, timeoutMs: Long = 15000, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        do {
            if (condition()) return
            SystemClock.sleep(125)
        } while (SystemClock.elapsedRealtime() < end)
        fail("Bounded condition not met: $label")
    }

    private fun stable(label: String, ms: Long, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + ms
        do {
            assertTrue(label, condition())
            SystemClock.sleep(150)
        } while (SystemClock.elapsedRealtime() < end)
    }

    @Suppress("DEPRECATION")
    private fun verifyIdentity() {
        Configurator.getInstance().setWaitForIdleTimeout(500L)
        Configurator.getInstance().setWaitForSelectorTimeout(1000L)
        assertEquals(pkg, BuildConfig.APPLICATION_ID)
        assertTrue(BuildConfig.DEBUG)
        assertEquals("1.0.10", BuildConfig.VERSION_NAME)
        assertEquals(11, BuildConfig.VERSION_CODE)
        assertEquals(pkg, app.packageName)
        assertEquals(pkg + ".test", ins.context.packageName)
        assertEquals(app.applicationInfo.uid, Process.myUid())
        assertEquals(34, Build.VERSION.SDK_INT)
        assertEquals("en", java.util.Locale.getDefault().language)
        assertEquals(args.getString("expectedApi"), Build.VERSION.SDK_INT.toString())
        assertEquals(args.getString("expectedModel"), Build.MODEL)
        assertEquals(args.getString("expectedHardware"), Build.HARDWARE)
        assertEquals(args.getString("expectedFingerprint"), Build.FINGERPRINT)
        val pm = app.packageManager
        val a = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        val t = pm.getPackageInfo(pkg + ".test", PackageManager.GET_SIGNING_CERTIFICATES)
        fun signer(info: android.content.pm.PackageInfo): String {
            return checkNotNull(info.signingInfo).apkContentsSigners.single().let { sha(it.toByteArray()) }
        }
        assertEquals(args.getString("debugCert"), signer(a))
        assertEquals(signer(a), signer(t))
        assertNotEquals("c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a", signer(a))
        assertEquals(11L, a.longVersionCode)
        assertEquals("1.0.10", a.versionName)
        assertTrue(app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val apk = File(app.applicationInfo.sourceDir)
        assertTrue(apk.isFile)
        assertEquals(args.getString("appBytes")!!.toLong(), apk.length())
        assertEquals(args.getString("appSha256"), sha(apk.readBytes()))
        assertTrue(app.applicationInfo.splitSourceDirs.isNullOrEmpty())
        assertFalse(app.isDeviceProtectedStorage)
    }

    data class Rows(val recipes: List<Recipe>, val steps: List<Step>, val cooks: List<Cook>,
                    val cookSteps: List<CookStep>, val seq: List<List<Any?>>,
                    val schema: List<List<Any?>>, val foreignErrors: List<List<Any?>>,
                    val version: List<List<Any?>>, val settings: Map<String, *>,
                    val diskSettings: Map<String, String>)

    private fun typed(sql: String): List<List<Any?>> =
        db.openHelper.writableDatabase.query(sql).use { c ->
            val result = ArrayList<List<Any?>>()
            while (c.moveToNext()) result += (0 until c.columnCount).map { i ->
                when (c.getType(i)) {
                    Cursor.FIELD_TYPE_NULL -> null
                    Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                    Cursor.FIELD_TYPE_STRING -> c.getString(i)
                    else -> error("Unexpected typed witness column")
                }
            }
            result
        }

    /** Independent read of the exact fresh synthetic app's durable XML, not SharedPreferences' process cache. */
    private fun diskSettings(): Map<String, String> {
        val dir = File(app.applicationInfo.dataDir, "shared_prefs")
        val xml = File(dir, "stoveside_prefs.xml")
        val backup = File(dir, "stoveside_prefs.xml.bak")
        check(!backup.exists()) { "Preference replacement still pending" }
        if (!xml.exists()) return emptyMap()
        check(xml.isFile && xml.canonicalFile.parentFile == dir.canonicalFile && xml.length() in 1..4096L)
        return xml.inputStream().use { input ->
            val parser = android.util.Xml.newPullParser()
            parser.setInput(input, "UTF-8")
            check(parser.nextTag() == XmlPullParser.START_TAG && parser.name == "map" && parser.depth == 1 && parser.attributeCount == 0)
            val map = LinkedHashMap<String, String>()
            while (parser.nextTag() == XmlPullParser.START_TAG) {
                check(parser.name == "string" && parser.depth == 2 && parser.attributeCount == 1)
                val name = checkNotNull(parser.getAttributeValue(null, "name"))
                check(name in setOf("lang", "alarm_mode") && !map.containsKey(name))
                map[name] = parser.nextText()
            }
            check(parser.eventType == XmlPullParser.END_TAG && parser.name == "map" && parser.depth == 1)
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                check(parser.eventType == XmlPullParser.TEXT && parser.isWhitespace)
            }
            map.toMap()
        }
    }

    private fun rows() = runBlocking {
        db.withTransaction {
            Rows(dao.recipes().sortedBy { it.id }, dao.allSteps().sortedBy { it.id },
                dao.allCooks().sortedBy { it.id }, dao.allCookSteps().sortedBy { it.id },
                typed("SELECT name,seq FROM sqlite_sequence ORDER BY name"),
                typed("SELECT type,name,tbl_name,sql FROM sqlite_master ORDER BY type,name"),
                typed("PRAGMA foreign_key_check"), typed("PRAGMA user_version"), prefs.all.toMap(), diskSettings())
        }
    }

    private fun assertFresh() {
        val s = rows()
        assertTrue(s.recipes.isEmpty() && s.steps.isEmpty() && s.cooks.isEmpty() && s.cookSteps.isEmpty())
        assertTrue(s.seq.isEmpty())
        assertTrue(s.foreignErrors.isEmpty())
        assertEquals(listOf(listOf(1L)), s.version)
        assertTrue(s.settings.isEmpty() && s.diskSettings.isEmpty())
        assertTrue(!archiveDir.exists() || archiveDir.listFiles()?.isEmpty() == true)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    private fun textIn(packageName: String, vararg variants: String): UiObject2? {
        for (value in variants) {
            val found = device.findObjects(By.pkg(packageName).text(value))
            // The same on-screen label can be exposed by two Compose ancestors.
            if (found.isNotEmpty()) return found.first()
        }
        return null
    }

    private fun appText(vararg variants: String, scroll: Boolean = false, rejectUnavailable:Boolean=false): UiObject2 {
        val end = SystemClock.elapsedRealtime() + if (scroll) 36000L else 18000L
        // Settings uses a real LazyColumn. A one-way flick cannot recover
        // when composition/scroll position is already past the target.
        // Use only current exact-package visible nodes, small bounded
        // down/up/down passes, and reacquire after each movement.
        val passes = listOf(Direction.DOWN, Direction.UP, Direction.DOWN)
        var pass = 0
        var moves = 0
        do {
            try {
                if(rejectUnavailable&&device.currentPackageName==pkg) {
                    val unavailable=listOf(
                        "当前更新入口暂不可用，结束提醒或恢复操作后重新进入设置。",
                        "The update controls are temporarily unavailable. Finish the reminder or restore and return to Settings."
                    ).any{label->device.findObjects(By.pkg(pkg).text(label)).any{node->
                        val bounds=node.visibleBounds;bounds.width()>0&&bounds.height()>0
                    }}
                    check(!unavailable){"Exact visible update controls unavailable on current Settings route"}
                }
                for (label in variants) {
                    device.findObjects(By.pkg(pkg).text(label)).firstOrNull {
                        val b = it.visibleBounds
                        b.width() > 0 && b.height() > 0
                    }?.let { return it }
                }
                if (scroll && device.currentPackageName == pkg && pass < passes.size &&
                    textIn(pkg, "设置", "Settings") != null &&
                    textIn(pkg, "确认替换本机数据？", "Replace local data?", "确认清空本机数据？", "Clear all local data?") == null) {
                    val direction = passes[pass]
                    val candidates = device.findObjects(By.pkg(pkg).scrollable(true)).filter {
                        val b = it.visibleBounds
                        b.width() >= device.displayWidth / 2 && b.height() >= device.displayHeight / 3
                    }
                    val scrollable = candidates.singleOrNull()
                    val canMoveMore = if (scrollable != null) {
                        scrollable.scroll(direction, 0.35f, 600)
                    } else {
                        // No ambiguous scrollable node selection: use a small
                        // slow gesture in the visible Settings content, not the
                        // fixed bottom navigation or a platform picker.
                        val x = device.displayWidth / 2
                        val y1 = device.displayHeight * 2 / 3
                        val y2 = device.displayHeight * 2 / 5
                        if (direction == Direction.DOWN) device.swipe(x, y1, x, y2, 60)
                        else device.swipe(x, y2, x, y1, 60)
                    }
                    moves++
                    if (!canMoveMore || moves >= 8) {
                        pass++
                        moves = 0
                    }
                    // Actual movement/Compose relayout, never a cached node.
                    SystemClock.sleep(250)
                }
            } catch (_: StaleObjectException) {
                // The exact current UI tree may change during a Compose frame.
                // Reobserve within the same finite deadline; no arbitrary click.
            }
            SystemClock.sleep(125)
        } while (SystemClock.elapsedRealtime() < end)
        error("Expected actual app text absent: " + variants.joinToString("/"))
    }

    private fun click(vararg labels: String, scroll: Boolean = false) = appText(*labels, scroll = scroll).click()
    private fun openSettings() = click("设置", "Settings")

    private fun settlePermission(granted: Boolean) {
        val controllers = setOf("com.android.permissioncontroller", "com.google.android.permissioncontroller")
        // AOSP grant_permissions.xml defines these exact message/first-choice
        // resource ids. Match known controller package + actual current UI +
        // app label/notification group; no shell pm grant/revoke or coordinate.
        fun nodes(controller: String, id: String): List<UiObject2> {
            return controllers.flatMap { resPackage ->
                device.findObjects(By.pkg(controller).res(resPackage + ":id/" + id))
            }.filter {
                val b = it.visibleBounds
                b.width() > 0 && b.height() > 0
            }
        }
        assertEquals(PackageManager.PERMISSION_DENIED,
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        val label = app.packageManager.getApplicationLabel(app.applicationInfo).toString()
        assertTrue(label == "StoveSide" || label == "灶暖")
        var exact: UiObject2? = null
        await("exact target notification permission prompt and choice resource", 18000) {
            // Accessibility's last-event package can be the covered app;
            // require a unique *currently visible* target-controller dialog
            // with both exact first-choice controls, not that mutable signal.
            val matches = try {
                controllers.mapNotNull { controller ->
                    val message = nodes(controller, "permission_message").singleOrNull()?.text.orEmpty()
                    val allow = nodes(controller, "permission_allow_button").singleOrNull()
                    val deny = nodes(controller, "permission_deny_button").singleOrNull()
                    val allowText = allow?.text
                    val denyText = deny?.text
                    if (message.contains(label) && message.contains("notification", ignoreCase = true) &&
                        allow != null && deny != null && allow.isEnabled && deny.isEnabled &&
                        allowText == "Allow" && (denyText == "Don't allow" || denyText == "Don’t allow")) {
                        if (granted) allow else deny
                    } else null
                }
            } catch (_: StaleObjectException) {
                emptyList()
            }
            exact = matches.singleOrNull()
            exact != null
        }
        mark("EXACT_TARGET_NOTIFICATION_PERMISSION_PROMPT_RESOURCE")
        checkNotNull(exact).click()
        await("explicit permission decision completed, exact controller controls gone, and app returned") {
            val controlsGone=try {
                controllers.all{controller->
                    listOf("permission_message","permission_allow_button","permission_deny_button").all{id->nodes(controller,id).isEmpty()}
                }
            }catch(_:StaleObjectException){false}
            controlsGone&&device.currentPackageName == pkg &&
                ((app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) == granted) &&
                manager.areNotificationsEnabled() == granted
        }
        mark(if (granted) "NOTIFICATION_PERMISSION_GRANTED" else "NOTIFICATION_PERMISSION_DENIED")
    }

    private val runtime get()=app.backupRuntime
    private val markerRoot get()=File(app.applicationInfo.dataDir,"no_backup/stoveside-original-install-fence-v1")
    private val fixedName="claim-v1"
    private val fixedBytes="DOT_SYNTHETIC_INVALID_UPDATER_SLOT_V1".toByteArray(Charsets.UTF_8)
    private fun verifyMarker(held:Boolean) {
        assertEquals(held,runtime.updateAdmissionHeld())
        assertEquals(!held,AndroidOriginalInstallFenceStore.noSlotsAtStartup(app))
        assertFalse(AndroidOriginalArchiveInspector.knownOwnPackage(app))
        if(held) {
            assertTrue(markerRoot.isDirectory)
            assertEquals(listOf(fixedName),checkNotNull(markerRoot.list()).sorted())
            val f=File(markerRoot,fixedName)
            assertTrue(f.isFile&&f.canonicalFile.parentFile==markerRoot.canonicalFile)
            assertEquals(fixedBytes.size.toLong(),f.length())
            assertArrayEquals(fixedBytes,f.readBytes())
        }else {
            assertFalse(markerRoot.exists())
        }
    }

    private fun runtimeDrained():Boolean {
        val a=runtime.accounting()
        return a.pending==0&&a.serviceTokens==0&&a.ledger.work==0&&a.ledger.uncertainWork==0&&
            a.ledger.services.isEmpty()&&!a.ledger.untrackedSafety
    }
    private fun scenarioVm(scenario:ActivityScenario<MainActivity>):StoveViewModel {
        var result:StoveViewModel?=null
        scenario.onActivity {result=ViewModelProvider(it)[StoveViewModel::class.java]}
        return checkNotNull(result)
    }
    private fun setEnglish() {
        val done=CountDownLatch(1);val status=AtomicReference<OriginalOrdinaryPreferenceWriter.Status>()
        main{I18n.setOwned(I18n.Lang.EN){status.set(it);done.countDown()}}
        assertTrue(done.await(10,TimeUnit.SECONDS))
        assertEquals(OriginalOrdinaryPreferenceWriter.Status.PERSISTED,status.get())
        assertEquals(mapOf("lang" to "en"),diskSettings())
    }

    private fun seedRecipe():Recipe=runBlocking {
        val r=Recipe(101L,"QA Update Recipe","synthetic note",false,1000L,1200L)
        db.withTransaction {
            dao.insertRecipe(r)
            dao.insertSteps(listOf(Step(102L,r.id,0,"QA Update Step",120,"synthetic step")))
        }
        r
    }
    private fun seedRunning(r:Recipe):CookStep=runBlocking {
        val now=System.currentTimeMillis()
        val c=Cook(103L,r.id,"QA Held Cook","running",now-1000L)
        val step=CookStep(104L,c.id,102L,0,"QA Held Step",300,"synthetic copy","running",now,now+300000L)
        db.withTransaction {dao.insertCook(c);dao.insertCookSteps(listOf(step))}
        step
    }

    private fun currentResumedActivity(scenario:ActivityScenario<MainActivity>):MainActivity {
        var current:MainActivity?=null
        scenario.onActivity{activity->
            assertEquals(Lifecycle.State.RESUMED,activity.lifecycle.currentState)
            assertFalse(activity.isFinishing);assertFalse(activity.isDestroyed)
            assertSame(app,activity.application)
            current=activity
        }
        return checkNotNull(current)
    }

    private fun tapExactVisibleSettingsCheck(scenario:ActivityScenario<MainActivity>,expected:MainActivity,phase:String) {
        check(phase in setOf("FIRST","RECREATED"))
        assertSame(expected,currentResumedActivity(scenario))
        assertEquals(pkg,device.currentPackageName)
        assertTrue(app.packageManager.packageInstaller.mySessions.isEmpty())
        // Observe the actual Settings-only update section before locating the
        // exact Check role Button, not an enabled Text child. Require actual
        // enabled/clickable accessibility state; no inaccessible-role fallback,
        // private visit token inference or callback-entry claim.
        appText("Timer alarm","到点提醒")
        mark(phase+"_REAL_SETTINGS_ONLY_CONTENT_VISIBLE")
        appText("Updates","版本更新",scroll=true)
        mark(phase+"_REAL_UPDATES_HEADING_VISIBLE")
        val check=exactActionControl("Check","检查更新",strictRoleIdentity=true,rejectUnavailable=true)
        assertSame(expected,currentResumedActivity(scenario))
        assertEquals(pkg,device.currentPackageName)
        assertNotNull(textIn(pkg,"Settings","设置"))
        assertEquals(pkg,check.applicationPackage)
        assertEquals("android.widget.Button",check.className)
        assertTrue(check.isEnabled)
        assertTrue(check.isClickable)
        mark(phase+"_REAL_EXACT_CHECK_ROLE_BUTTON_VISIBLE_ENABLED_CLICKABLE")
        check.click()
    }

    private fun assertNoUpdateNativeUi() {
        assertNull(textIn(pkg,"Checking…","检查中…","Download","下载到手机","Install","安装",
            "Continue system confirmation","继续系统安装确认","Open system permission settings","打开系统授权设置",
            "Discard download","取消下载"))
        assertFalse(runtime.updateAdmissionHeld())
        assertTrue(runtimeDrained())
        val native=main {cn.levanll.stoveside.update.AndroidOriginalUpdateProcess.session}
        assertFalse(native.isCommitRiskHeld());assertFalse(native.isStatusCapabilityHeld())
        assertFalse(native.isQuarantined())
        assertTrue(app.packageManager.packageInstaller.mySessions.isEmpty())
        verifyMarker(false)
    }
    private fun exactActionControl(vararg labels:String,strictRoleIdentity:Boolean=false,rejectUnavailable:Boolean=false):UiObject2 {
        appText(*labels,scroll=true,rejectUnavailable=rejectUnavailable)
        val exact=labels.flatMap{label->device.findObjects(By.pkg(pkg).text(label))}.filter{node->
            val bounds=node.visibleBounds;bounds.width()>0&&bounds.height()>0
        }
        // Disabled Compose buttons can expose an enabled Text child.
        // Resolve the nearest actual role Button with bounds containing that
        // exact label; if no button role is available, a unique visible label
        // permits a real tap but cannot establish disabled accessibility state.
        val buttons=exact.mapNotNull{text->
            val textBounds=text.visibleBounds
            var current:UiObject2?=text
            repeat(5) {
                val node=current?:return@mapNotNull null
                if(node.applicationPackage==pkg&&node.className=="android.widget.Button"&&
                    node.visibleBounds.contains(textBounds))return@mapNotNull node
                current=node.parent
            }
            null
        }
        if(buttons.isNotEmpty()) {
            if(strictRoleIdentity) {
                // Every exact visible label must resolve to the same actual
                // role node; never collapse different nodes by bounds alone.
                check(buttons.size==exact.size)
                return buttons.distinct().single()
            }
            return buttons.distinctBy{it.visibleBounds.toShortString()}.single()
        }
        check(!strictRoleIdentity){"Exact accessible Check Button role not exposed"}
        return exact.single()
    }

    private fun tapHeldControlsNoEffect(scenario:ActivityScenario<MainActivity>,phase:String) {
        check(phase in setOf("COLD","SYNTHETIC"))
        val activity=currentResumedActivity(scenario)
        appText("Timer alarm","到点提醒")
        mark(phase+"_REAL_SETTINGS_ONLY_CONTENT_VISIBLE")
        assertTrue(runtime.updateAdmissionHeld());assertTrue(runtime.updateHeld.value)
        appText("更新状态尚未核实：暂缓新计时、修改、备份导出和恢复。仍可查看、确认提醒和暂停。请到设置核实更新；切勿卸载或清除数据。",
            "Update state is not yet settled: new timers, edits, backup export and restore are held. Viewing, alarm acknowledgment and pausing remain available. Check Updates in Settings; do not uninstall or clear data.")
        mark(phase+"_REAL_HELD_BANNER_VISIBLE")
        for(labels in listOf(arrayOf("导出备份","Export"),arrayOf("导入恢复","Import"),arrayOf("试听","Try it"))) {
            val control=exactActionControl(*labels)
            assertSame(activity,currentResumedActivity(scenario))
            assertEquals(pkg,device.currentPackageName)
            assertNotNull(textIn(pkg,"Settings","设置"))
            control.click()
            stable("actual held Settings tap cannot open picker or preview",1500) {
                device.currentPackageName==pkg&&runtime.updateAdmissionHeld()&&runtime.updateHeld.value&&
                    !OriginalImportActor.busy.value&&runtime.noOriginalImportClaim()&&
                    !AlarmDismissAuthority.hasPending(-1L,0L,AlarmDismissAuthority.generation())&&
                    textIn(pkg,"Test: timer done","试听：到点了")==null
            }
        }
    }
    private fun assertStartCookDenied(vm:StoveViewModel,r:Recipe) {
        val result=AtomicReference<CatalogActionResult>()
        val done=CountDownLatch(1)
        main{vm.startCook(r){result.set(it);done.countDown()}}
        assertTrue(done.await(10,TimeUnit.SECONDS))
        assertEquals(CatalogActionResult.StorageUnconfirmed,result.get())
    }
    private fun assertPreferenceDenied(target:I18n.Lang) {
        val result=AtomicReference<OriginalOrdinaryPreferenceWriter.Status>()
        val done=CountDownLatch(1)
        main{I18n.setOwned(target){result.set(it);done.countDown()}}
        assertTrue(done.await(10,TimeUnit.SECONDS))
        assertEquals(OriginalOrdinaryPreferenceWriter.Status.BUSY,result.get())
    }

    @Test fun actualNoMarkerRealSettingsDebugTrustNegative() {
        verifyIdentity();mark("IDENTITY")
        assertFresh();verifyMarker(false);setEnglish();val r=seedRecipe()
        assertTrue(runBlocking{dao.recipes()}.contains(r))
        mark("ACTUAL_COLD_NO_MARKER_WRITES_OPEN")
        val initial=rows()
        ActivityScenario.launch(MainActivity::class.java).use { scenario->
            settlePermission(false)
            await("startup accounting drained",20000){runtimeDrained()}
            openSettings()
            val firstActivity=currentResumedActivity(scenario)
            tapExactVisibleSettingsCheck(scenario,firstActivity,"FIRST")
            stable("visible Check tap on debug pin-negative app has no native effect",1500){device.currentPackageName==pkg&&runtimeDrained()}
            assertNoUpdateNativeUi()
            mark("REAL_SETTINGS_CHECK_TAP_NO_NATIVE_EFFECT_DEBUG_PIN_NEGATIVE")
            click("Recipes","食谱")
            appText("QA Update Recipe")
            openSettings()
            assertSame(firstActivity,currentResumedActivity(scenario))
            scenario.recreate()
            val recreated=currentResumedActivity(scenario)
            assertNotSame(firstActivity,recreated)
            assertTrue(main{firstActivity.isDestroyed})
            // Actual navigation away and back gives a fresh Settings route
            // before proving its top content; no gesture on another tab.
            click("Recipes","食谱")
            appText("QA Update Recipe")
            openSettings()
            await("recreated startup accounting drained",20000){runtimeDrained()}
            tapExactVisibleSettingsCheck(scenario,recreated,"RECREATED")
            stable("recreated actual Settings Check tap has no native effect",1500){device.currentPackageName==pkg&&runtimeDrained()}
            assertNoUpdateNativeUi()
            assertEquals(initial,rows())
            mark("REAL_NAVIGATION_AND_RECREATED_ACTIVITY_CHECK_TAP_NO_NATIVE_EFFECT")
        }
        verifyIdentity();verifyMarker(false)
        mark("TERMINAL_IDENTITY")
    }

    @Test fun actualColdMarkerHeldRealSettingsAndPause() {
        verifyIdentity();mark("IDENTITY")
        assertFresh();verifyMarker(true)
        val r=seedRecipe();val step=seedRunning(r);val initial=rows()
        mark("ACTUAL_COLD_FIXED_SLOT_HELD")
        ActivityScenario.launch(MainActivity::class.java).use {scenario->
            settlePermission(false)
            val vm=scenarioVm(scenario)
            await("real timer service live",20000) {
                runtime.accounting().ledger.services[BackupProcessFence.ServicePhase.LIVE]?.let{it>0}==true
            }
            openSettings()
            tapHeldControlsNoEffect(scenario,"COLD")
            assertEquals(initial,rows())
            mark("REAL_HELD_SETTINGS_EXPORT_IMPORT_PREVIEW_TAPS_NO_EFFECT")
            assertStartCookDenied(vm,r)
            val note=AtomicReference<NoteSaveResult>();val done=CountDownLatch(1)
            main{vm.updateNote(step,"forbidden synthetic note"){note.set(it);done.countDown()}}
            assertTrue(done.await(10,TimeUnit.SECONDS));assertEquals(NoteSaveResult.StorageUnconfirmed,note.get())
            assertPreferenceDenied(I18n.Lang.EN)
            main {vm.tryAlarm()}
            assertFalse(AlarmDismissAuthority.hasPending(-1L,0L,AlarmDismissAuthority.generation()))
            assertEquals(initial,rows())
            assertTrue(runtime.updateAdmissionHeld())
            mark("ACTUAL_VM_WRITE_AND_PREF_REFUSALS")
            click("在煮","Cooking")
            val paused=AtomicReference<StepPauseResult>();val pauseDone=CountDownLatch(1)
            main{vm.pauseStep(step){paused.set(it);pauseDone.countDown()}}
            assertTrue(pauseDone.await(15,TimeUnit.SECONDS))
            assertEquals(StepPauseResult.Paused,paused.get())
            val after=runBlocking{dao.cookSteps(step.cookId).single()}
            assertTrue(after.durationSec in 1..300)
            assertEquals(step.copy(status="pending",startedAt=null,dueAt=null,durationSec=after.durationSec),after)
            await("actual pause writer and service fully drained",20000){runtimeDrained()}
            assertEquals(initial.copy(cookSteps=listOf(after)),rows())
            assertNull(AlarmDismissAuthority.currentSound())
            assertTrue(manager.activeNotifications.isEmpty())
            verifyMarker(true)
            mark("ACTUAL_EXISTING_PAUSE_AND_DRAIN")
        }
        verifyIdentity();verifyMarker(true)
        mark("TERMINAL_HELD_MARKER_UNCHANGED")
    }

    @Test fun actualExportPickerAndSyntheticCrossOwnerBothOrders() {
        verifyIdentity();mark("IDENTITY")
        assertFresh();verifyMarker(false);setEnglish();val r=seedRecipe()
        mark("ACTUAL_COLD_NO_MARKER_WRITES_OPEN")
        val initial=rows()
        mark("EXPORT_PRIOR_TYPED_ROWS_OBSERVED")
        ActivityScenario.launch(MainActivity::class.java).use { scenario->
            mark("EXPORT_REAL_ACTIVITY_LAUNCHED")
            settlePermission(false)
            val vm=scenarioVm(scenario)
            await("startup accounting drained",20000){runtimeDrained()}
            openSettings()
            appText("Timer alarm","到点提醒")
            mark("EXPORT_REAL_SETTINGS_ONLY_CONTENT_VISIBLE")
            val firstExport=exactActionControl("Export","导出备份")
            assertTrue(firstExport.isEnabled);firstExport.click()
            await("actual official CreateDocument foreground"){device.currentPackageName in docsPkgs}
            assertEquals(1,runtime.accounting().ledger.work)
            assertNull(main{runtime.reserveOriginalUpdate(false)})
            assertNull(main{runtime.reserveOriginalUpdate(true)})
            assertNull(main{runtime.beginExportPicker()})
            mark("ACTUAL_EXPORT_PICKER_EXCLUDES_SYNTHETIC_UPDATE")
            device.pressBack()
            await("actual cancel returns and exact picker work drained",20000){device.currentPackageName==pkg&&runtimeDrained()}
            assertEquals(initial,rows())
            mark("PICKER_CANCEL_EXACT_DRAIN")
            // Direct owner is synthetic, never real native update/commit.
            val owner=checkNotNull(main{runtime.reserveOriginalUpdate(false)?.also{runtime.publishOriginalUpdateStatus()}})
            try {
                assertTrue(runtime.updateAdmissionHeld())
                assertNull(main{runtime.beginExportPicker()})
                click("Recipes","食谱");appText("QA Update Recipe")
                openSettings()
                tapHeldControlsNoEffect(scenario,"SYNTHETIC")
                assertEquals(initial,rows())
                assertStartCookDenied(vm,r);assertPreferenceDenied(I18n.Lang.ZH)
                main{vm.tryAlarm()}
                assertFalse(AlarmDismissAuthority.hasPending(-1L,0L,AlarmDismissAuthority.generation()))
                click("Recipes","食谱");appText("QA Update Recipe")
                assertEquals(initial,rows())
                mark("SYNTHETIC_CROSS_OWNER_EXCLUDES_REAL_UI_VM")
            }finally {
                assertTrue(main{runtime.releaseOriginalUpdate(owner,false).also{runtime.publishOriginalUpdateStatus()}})
            }
            assertFalse(runtime.updateAdmissionHeld())
            assertFalse(main{runtime.releaseOriginalUpdate(owner,false)})
            openSettings()
            appText("Timer alarm","到点提醒")
            val enabled=exactActionControl("Export","导出备份")
            assertTrue(enabled.isEnabled)
            enabled.click()
            await("fresh exact platform picker after synthetic release"){device.currentPackageName in docsPkgs}
            device.pressBack()
            await("fresh exact cancel drains"){device.currentPackageName==pkg&&runtimeDrained()}
            assertEquals(initial,rows())
            mark("SYNTHETIC_EXACT_RELEASE_ORDINARY_RECOVERY")
        }
        verifyIdentity();verifyMarker(false)
        mark("TERMINAL_IDENTITY")
    }

}
