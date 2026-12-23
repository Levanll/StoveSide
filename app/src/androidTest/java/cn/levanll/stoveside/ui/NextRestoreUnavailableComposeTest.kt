package cn.levanll.stoveside.ui

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.backup.BackupService
import cn.levanll.stoveside.backup.ImportResult
import cn.levanll.stoveside.data.StoveRepository
import cn.levanll.stoveside.data.dao.StoveDao
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.screen.AboutDataDisclosure
import cn.levanll.stoveside.ui.screen.FullDataCopySection
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/** Disposable Next-only card and direct deny-path tests; never open a real URI, file or DAO. */
@RunWith(AndroidJUnit4::class)
class NextRestoreUnavailableComposeTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var originalLanguage: I18n.Lang
    private var languageChanged = false

    @Before fun guard() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("next_restore_disposable") == "true")
        check(args.getString("next_restore_synthetic") == "true")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        check(inst.targetContext.packageName == "cn.levanll.stoveside.next.debug")
        check(inst.context.packageName == inst.targetContext.packageName + ".test")
        check((inst.targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        originalLanguage = I18n.lang
    }

    @After fun cleanup() {
        if (::originalLanguage.isInitialized && languageChanged) compose.runOnUiThread { I18n.set(originalLanguage) }
    }

    @Test fun directRestoreEntryPointsDenyBeforeContextFileOrDaoAccess() = runBlocking {
        val resolverCalls = AtomicInteger()
        val filesCalls = AtomicInteger()
        val contextCalls = AtomicInteger()
        val daoCalls = AtomicInteger()
        val fileCalls = AtomicInteger()
        fun denied(counter: AtomicInteger): Nothing {
            counter.incrementAndGet()
            throw AssertionError("Synthetic access trap")
        }
        // Null base: all unoverridden ContextWrapper operations fail rather than reaching the app.
        val context = object : ContextWrapper(null) {
            override fun getContentResolver(): ContentResolver = denied(resolverCalls)
            override fun getFilesDir(): File = denied(filesCalls)
            override fun getCacheDir(): File = denied(filesCalls)
            override fun getApplicationContext(): Context = denied(contextCalls)
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = denied(contextCalls)
        }
        val dao = Proxy.newProxyInstance(
            StoveDao::class.java.classLoader, arrayOf(StoveDao::class.java),
        ) { _, _, _ -> denied(daoCalls) } as StoveDao
        val service = BackupService(context, StoveRepository(dao))
        val uri = Uri.parse("content://stove-next-restore-qa.invalid/never-open")
        val file = object : File("next-restore-inert-never-open.json") {
            override fun getPath(): String = denied(fileCalls)
            override fun exists(): Boolean = denied(fileCalls)
            override fun length(): Long = denied(fileCalls)
        }
        repeat(2) {
            assertSame(ImportResult.Unavailable, service.importFrom(uri))
            assertSame(ImportResult.Unavailable, service.restoreFromSnapshot(file))
        }
        assertEquals(0, resolverCalls.get())
        assertEquals(0, filesCalls.get())
        assertEquals(0, contextCalls.get())
        assertEquals(0, daoCalls.get())
        assertEquals(0, fileCalls.get())
    }

    @Test fun bilingualDataCopyCardHasNoRestoreActionAndDistinguishesSystemBackup() {
        val fakeExports = AtomicInteger()
        compose.runOnUiThread { languageChanged = true; I18n.set(I18n.Lang.ZH) }
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FullDataCopySection(onExport = { fakeExports.incrementAndGet() })
                    AboutDataDisclosure()
                }
            }
        }
        fun see(text: String) {
            compose.onNodeWithText(text).performScrollTo().assertIsDisplayed()
        }
        fun tap(text: String) {
            compose.onNodeWithText(text).performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        }
        fun missing(text: String) = compose.onNodeWithText(text).assertDoesNotExist()

        see("数据")
        see("Next 暂不支持应用内导入或恢复。导出文件仅是数据副本，尚未验证能否用于恢复；你选择的存储提供方可能将文件同步到云端。请保留旧版应用及其数据。")
        see("食谱和烹饪记录默认保存在本机。应用本身不提供云同步；根据设备和 Android 设置，系统可能备份或转移应用数据。导出数据副本时，文件会保存到你选择的位置，存储提供方可能同步到云端。Next 暂不支持应用内导入或恢复。Next 的应用内更新渠道暂未启用。")
        missing("导入恢复")
        missing("导入")
        missing("恢复")
        assertEquals(0, fakeExports.get())
        tap("导出数据副本")
        assertEquals(1, fakeExports.get())
        compose.runOnIdle { I18n.set(I18n.Lang.EN) }
        see("Data")
        see("In-app import and restore are unavailable in Next. Exports are data copies, not verified recovery backups; your selected storage provider may sync the file to the cloud. Keep the legacy app and its data.")
        see("Recipes and cooking records stay on this device by default. The app does not sync to the cloud; depending on your device and Android settings, the system may back up or transfer app data. If you export a data copy, the file is saved to the location you choose, and the storage provider may sync it to the cloud. In-app import and restore are unavailable in Next. The in-app Next update channel is not available yet.")
        missing("Import")
        missing("Restore")
        missing("Import and restore")
        assertEquals(1, fakeExports.get())
        tap("Export data copy")
        assertEquals(2, fakeExports.get())
    }
}
