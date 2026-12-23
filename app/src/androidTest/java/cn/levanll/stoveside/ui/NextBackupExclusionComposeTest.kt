package cn.levanll.stoveside.ui

import android.content.pm.ApplicationInfo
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
import cn.levanll.stoveside.R
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.screen.AboutDataDisclosure
import cn.levanll.stoveside.ui.screen.FullDataCopySection
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser
import java.util.concurrent.atomic.AtomicInteger

/** Disposable Next-only packaged resources and isolated disclosure; no actual backup or transfer. */
@RunWith(AndroidJUnit4::class)
class NextBackupExclusionComposeTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var originalLanguage: I18n.Lang
    private var languageChanged = false

    @Before fun guard() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("next_backup_policy_disposable") == "true")
        check(args.getString("next_backup_policy_synthetic") == "true")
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

    @Test fun packagedBackupPolicyResourcesExcludeEveryDomain() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(0, ctx.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
        val domains = listOf("root", "file", "database", "sharedpref", "external",
            "device_root", "device_file", "device_database", "device_sharedpref")
        fun verify(id: Int, name: String, expected: List<String>) {
            assertEquals("xml", ctx.resources.getResourceTypeName(id))
            assertEquals(name, ctx.resources.getResourceEntryName(id))
            val events = mutableListOf<String>()
            val parser = ctx.resources.getXml(id)
            try {
                while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                    when (parser.eventType) {
                        XmlPullParser.START_TAG -> {
                            assertTrue(parser.namespace.isNullOrEmpty())
                            if (parser.name == "exclude") {
                                assertEquals(2, parser.attributeCount)
                                val attributes = (0 until parser.attributeCount).associate {
                                    assertTrue(parser.getAttributeNamespace(it).isNullOrEmpty())
                                    parser.getAttributeName(it) to parser.getAttributeValue(it)
                                }
                                assertEquals(setOf("domain", "path"), attributes.keys)
                                assertEquals(".", attributes["path"])
                                events.add("start:${parser.depth}:exclude:${attributes["domain"]}")
                            } else {
                                assertEquals(0, parser.attributeCount)
                                events.add("start:${parser.depth}:${parser.name}")
                            }
                        }
                        XmlPullParser.END_TAG -> events.add("end:${parser.depth}:${parser.name}")
                        XmlPullParser.TEXT -> assertTrue(parser.text.isNullOrBlank())
                    }
                    parser.next()
                }
            } finally {
                parser.close()
            }
            assertEquals(expected, events)
        }
        val legacy = listOf("start:1:full-backup-content") +
            domains.flatMap { listOf("start:2:exclude:$it", "end:2:exclude") } +
            listOf("end:1:full-backup-content")
        val modern = listOf("start:1:data-extraction-rules") +
            listOf("cloud-backup", "device-transfer").flatMap { section ->
                listOf("start:2:$section") +
                    domains.flatMap { listOf("start:3:exclude:$it", "end:3:exclude") } +
                    listOf("end:2:$section")
            } + listOf("end:1:data-extraction-rules")
        verify(R.xml.next_backup_exclusions, "next_backup_exclusions", legacy)
        verify(R.xml.next_data_extraction_rules, "next_data_extraction_rules", modern)
    }

    @Test fun bilingualDisclosuresDescribeRequestedBackupExclusionsAndRecoveryLimits() {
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
        see("Next 请求 Android 关闭自动备份，并配置云备份和设备间转移的应用数据排除规则。在遵守规则的设备上，换机或重装不会自动恢复食谱、烹饪记录或设置；不同厂商的迁移行为可能不同。应用内导入或恢复暂不可用。导出文件仅是数据副本，尚未验证能否用于恢复；存储提供方可能将文件同步到云端。请保留旧版应用及其数据。")
        see("食谱和烹饪记录保存在本机。应用本身不提供云同步。Next 请求关闭 Android 自动备份，并配置云备份和设备间转移排除规则；遵守规则的设备在重装或换机时不会自动恢复食谱、烹饪记录或设置，厂商行为可能不同。导出数据副本会保存到你选择的位置，存储提供方可能同步到云端。Next 暂不支持应用内导入或恢复，应用内更新渠道也暂未启用。")
        missing("导入恢复")
        missing("导入")
        missing("恢复")
        assertEquals(0, fakeExports.get())
        tap("导出数据副本")
        assertEquals(1, fakeExports.get())
        compose.runOnIdle { I18n.set(I18n.Lang.EN) }
        see("Data")
        see("Next requests that Android disable automatic backups and excludes app data in its cloud-backup and device-transfer rules. On devices that honor these rules, recipes, cooking records and settings will not be restored automatically after reinstalling or moving devices; manufacturer transfer behavior may vary. In-app import and restore are unavailable. Exports are data copies, not verified recovery backups; the storage provider may sync the file to the cloud. Keep the legacy app and its data.")
        see("Recipes and cooking records stay on this device. The app does not sync to the cloud. Next requests that Android disable automatic backups and has exclusion rules for cloud backup and device transfer. Devices that honor the rules will not automatically restore recipes, cooking records or settings after reinstalling or moving devices; manufacturer behavior may vary. Exported data copies are saved to the location you choose, and the storage provider may sync them to the cloud. In-app import, restore and the Next update channel are unavailable.")
        missing("Import")
        missing("Restore")
        missing("Import and restore")
        assertEquals(1, fakeExports.get())
        tap("Export data copy")
        assertEquals(2, fakeExports.get())
    }
}
