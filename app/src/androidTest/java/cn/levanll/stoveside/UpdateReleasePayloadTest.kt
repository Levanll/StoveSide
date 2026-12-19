package cn.levanll.stoveside

import android.os.Build
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.update.UpdateChecker
import java.lang.reflect.InvocationTargetException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UpdateReleasePayloadTest {
    @Test
    fun malformedResponseCannotBecomeSuccessfulVersionComparison() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("stoveReleaseTagQaDisposable"))
        assertEquals("cn.levanll.stoveside.debug", context.packageName)
        assertTrue(BuildConfig.DEBUG)
        assertEquals(34, Build.VERSION.SDK_INT)
        assertEquals("ranchu", Build.HARDWARE)
        assertEquals("x86_64", Build.SUPPORTED_ABIS.firstOrNull())
        val db = context.getDatabasePath("stoveside.db")
        fun dbAbsent() = listOf("", "-wal", "-shm").none { db.resolveSibling(db.name + it).exists() }
        assertTrue(dbAbsent())
        fun evidence(message: String) {
            instrumentation.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", message) })
        }

        val parser = UpdateChecker::class.java.getDeclaredMethod("parse", JSONObject::class.java)
        parser.isAccessible = true
        fun parse(json: JSONObject) = parser.invoke(UpdateChecker, json) as UpdateChecker.Release
        val invalid = listOf(JSONObject(), JSONObject().put("tag_name", JSONObject.NULL),
            JSONObject().put("tag_name", 107), JSONObject().put("tag_name", "v1.0.7-beta"),
            JSONObject().put("tag_name", "v2147483648.0.0"))
        for (payload in invalid) {
            val ex = runCatching { parse(payload) }.exceptionOrNull()
            assertTrue(ex is InvocationTargetException)
            assertTrue(ex?.cause is IllegalStateException)
            assertEquals("Invalid release version", ex?.cause?.message)
        }
        evidence("UPDATE_TAG_MALFORMED_REJECTED")
        fun asset(version: String, size: Long) = JSONObject()
            .put("name", "StoveSide-$version.apk")
            .put("browser_download_url", "https://example.invalid/StoveSide-$version.apk")
            .put("size", size)
        for (version in listOf("1.0.7", "1.0.8")) {
            val fixture = JSONObject().put("tag_name", "v$version").put("body", "Synthetic release")
                .put("assets", JSONArray().put(asset("9.9.9", 500L)).put(asset(version, 123L)))
            val out = parse(fixture)
            assertEquals(version, out.versionName)
            assertEquals("Synthetic release", out.notes)
            assertEquals("StoveSide-$version.apk", out.apkName)
            assertEquals("https://example.invalid/StoveSide-$version.apk", out.apkUrl)
            assertEquals(123L, out.sizeBytes)
        }
        val wrong = parse(JSONObject().put("tag_name", "v1.0.8")
            .put("assets", JSONArray().put(asset("1.0.7", 123L))))
        assertTrue(wrong.apkUrl.isEmpty())
        evidence("UPDATE_TAG_VALID_ASSET_RULES_UNCHANGED")
        assertFalse(db.exists())
        assertTrue(dbAbsent())
        evidence("UPDATE_TAG_NO_DATABASE")
    }
}
