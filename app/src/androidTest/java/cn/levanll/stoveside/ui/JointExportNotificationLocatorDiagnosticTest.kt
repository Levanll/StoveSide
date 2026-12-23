package cn.levanll.stoveside.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Read-only, bounded diagnostic of the natural permission prompt on a disposable test app.
 * No selection, grant, denial, coordinate, Back, hierarchy walk, screenshot or raw text output.
 */
@RunWith(AndroidJUnit4::class)
class JointExportNotificationLocatorDiagnosticTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val target = "cn.levanll.stoveside.next.debug"
    private val namespaces = listOf("com.android.permissioncontroller", "com.google.android.permissioncontroller")
    private val entries = listOf("permission_message", "permission_deny_button", "permission_deny_and_dont_ask_again_button")
    private val ids = namespaces.flatMap { ns -> entries.map { "$ns:id/$it" } }
    private val noQuery = "N/N/N/NA/NA"

    private fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("notification_locator_disposable") == "true")
        check(args.getString("notification_locator_synthetic") == "true")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        check(inst.targetContext.packageName == target)
        check(inst.context.packageName == "$target.test")
        check((inst.targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        check(inst.targetContext.resources.configuration.locales[0].toLanguageTag() == "en-US")
        assertDenied()
    }

    private fun assertDenied() {
        assertEquals(PackageManager.PERMISSION_DENIED,
            inst.targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
    }

    private fun flagObservation(): String = try {
        val info = inst.uiAutomation.serviceInfo
        if (info == null) "UNKNOWN"
        else if (info.flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS != 0) "YES" else "NO"
    } catch (_: RuntimeException) { "UNKNOWN" }

    private data class ApplicationObservation(val state: String, val info: ApplicationInfo?)
    private fun applicationObservation(owner: String): ApplicationObservation {
        val info = try { inst.targetContext.packageManager.getApplicationInfo(owner, 0) }
        catch (_: PackageManager.NameNotFoundException) { return ApplicationObservation("PM_UNAVAILABLE", null) }
        catch (_: RuntimeException) { return ApplicationObservation("PM_UNAVAILABLE", null) }
        if (info.packageName != owner || info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0) {
            return ApplicationObservation("PM_UNTRUSTED", null)
        }
        return ApplicationObservation("SYSTEM", info)
    }

    private fun resourceObservation(app: ApplicationObservation): List<String> {
        val info = app.info ?: return List(6) { "UNAVAILABLE" }
        val resources = try { inst.targetContext.packageManager.getResourcesForApplication(info) }
        catch (_: PackageManager.NameNotFoundException) { return List(6) { "UNAVAILABLE" } }
        catch (_: RuntimeException) { return List(6) { "UNAVAILABLE" } }
        return namespaces.flatMap { ns ->
            entries.map { entry ->
                try {
                    val id = resources.getIdentifier(entry, "id", ns)
                    if (id == 0) "ABSENT" else if (resources.getResourceName(id) == "$ns:id/$entry") "EXACT" else "OTHER"
                } catch (_: Resources.NotFoundException) { "UNAVAILABLE" }
                catch (_: RuntimeException) { "UNAVAILABLE" }
            }
        }
    }

    private fun capped(count: Int): String = when (count) { 0 -> "0"; 1 -> "1"; else -> "2+" }

    private fun exactText(node: AccessibilityNodeInfo, expected: Set<String>): String {
        val text = node.text ?: return "UNKNOWN"
        if (text.length > 128) return "UNKNOWN"
        val normalized = text.toString().trim().replace(Regex("\\s+"), " ")
        return if (normalized in expected) "MATCH" else "DIFFERENT"
    }

    private data class EntryObservation(val record: String, val stop: Boolean = false)
    private fun observeEntry(root: AccessibilityNodeInfo, owner: String, index: Int, expected: String): EntryObservation {
        val id = ids[index]
        val raw = try { root.findAccessibilityNodeInfosByViewId(id) }
        catch (_: RuntimeException) { return EntryObservation(noQuery) }
        if (raw.size > 32) return EntryObservation("LIMIT/N/N/NA/NA", true)
        val visible = raw.filter { it.isVisibleToUser && it.packageName?.toString() == owner }
        val exact = visible.filter { it.viewIdResourceName == id }
        var message = "NA"
        var deny = "NA"
        if (exact.size == 1) {
            val node = exact.single()
            if (index % entries.size == 0) {
                message = exactText(node, setOf(expected))
            } else {
                val text = exactText(node, setOf("Don't allow", "Don’t allow"))
                deny = when {
                    text == "UNKNOWN" -> "UNKNOWN"
                    text == "MATCH" && node.isEnabled && node.isClickable -> "MATCH"
                    else -> "DIFFERENT"
                }
            }
        }
        return EntryObservation(listOf(capped(raw.size), capped(visible.size), capped(exact.size), message, deny).joinToString("/"))
    }

    private data class Sample(val window: String, val records: List<String>, val limit: Boolean = false)
    private fun sample(root: AccessibilityNodeInfo, owner: String, expected: String): Sample {
        val records = ArrayList<String>(ids.size)
        for (i in ids.indices) {
            val result = observeEntry(root, owner, i, expected)
            records.add(result.record)
            if (result.stop) {
                while (records.size < ids.size) records.add(noQuery)
                return Sample("SAME", records, true)
            }
        }
        return Sample("SAME", records)
    }

    private fun observe(): String {
        val flag = flagObservation()
        val label = inst.targetContext.applicationInfo.loadLabel(inst.targetContext.packageManager).toString()
        val allowedLabel = label == "StoveSide Next" || label == "灶暖 Next"
        val labelState = if (allowedLabel) "KNOWN" else "UNKNOWN"
        val expected = if (allowedLabel) "Allow $label to send you notifications?" else ""
        val end = SystemClock.elapsedRealtime() + 15000
        var owner: String? = null
        var root: AccessibilityNodeInfo? = null
        var initial = "ROOT_NULL"
        while (SystemClock.elapsedRealtime() < end) {
            val current = inst.uiAutomation.rootInActiveWindow
            val pkg = current?.packageName?.toString()
            initial = when {
                current == null -> "ROOT_NULL"
                pkg == target -> "APP"
                pkg in namespaces -> "CONTROLLER"
                else -> "OTHER"
            }
            if (current != null && pkg in namespaces) {
                owner = pkg
                root = current
                break
            }
            SystemClock.sleep(250)
        }
        var outcome = "NOT_OBSERVED"
        var app = ApplicationObservation("NOT_OBSERVED", null)
        val samples = ArrayList<Sample>(3)
        if (owner != null && root != null) {
            app = applicationObservation(owner)
            if (app.state == "PM_UNTRUSTED") {
                outcome = "PM_UNTRUSTED"
            } else if (!allowedLabel) {
                outcome = "LABEL_UNKNOWN"
            } else {
                outcome = "OBSERVED"
                val window = root.windowId
                val first = root
                for (i in 0..2) {
                    val current = if (i == 0) first else {
                        SystemClock.sleep(250)
                        inst.uiAutomation.rootInActiveWindow
                    }
                    if (current == null) {
                        samples.add(Sample("LOST", List(6) { noQuery }))
                        outcome = "ROOT_LOST"
                        break
                    }
                    if (current.packageName?.toString() != owner || current.windowId != window) {
                        samples.add(Sample("CHANGED", List(6) { noQuery }))
                        outcome = "ROOT_CHANGED"
                        break
                    }
                    val result = sample(current, owner, expected)
                    samples.add(result)
                    if (result.limit) { outcome = "LIMIT"; break }
                }
            }
        }
        // Resource-table lookup comes after bounded UI observations, not before first sample.
        val resourceIds = resourceObservation(app)
        val ownerEnum = when (owner) { namespaces[0] -> "AOSP"; namespaces[1] -> "GMS"; else -> "NONE" }
        val records = samples.joinToString("~") { it.window + ":" + it.records.joinToString(",") }
        return "v1;owner=$ownerEnum;initial=$initial;flag=$flag;label=$labelState;pm=${app.state};resources=${resourceIds.joinToString(",")};count=${samples.size};samples=$records;outcome=$outcome"
    }

    @Test fun readOnlyExactNotificationLocatorObservation() {
        guard()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val record = try { observe() } finally {
            try { assertDenied() } finally { scenario.close() }
        }
        assertDenied()
        check(record.length <= 2048 && record.all { it in ' '..'~' })
        inst.sendStatus(2, Bundle().apply { putString("joint_notification_diagnostic", record) })
    }
}
