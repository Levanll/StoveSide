package cn.levanll.stoveside.backup

import cn.levanll.stoveside.backup.BackupPreferenceTransition.Key
import cn.levanll.stoveside.backup.BackupStateWitness.Cell
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class BackupPreferenceTransitionTest {
    @Test fun absentDefaultExplicitWriteAndOnlySelectedKeyChanges() {
        val empty=checkNotNull(BackupPreferenceTransition.capture(emptyMap<String,String>()))
        assertTrue(empty.prefs.raw.isEmpty())
        assertEquals("zh",empty.prefs.effectiveLang)
        assertEquals("sound_vibrate",empty.prefs.effectiveAlarmMode)
        val default=checkNotNull(BackupPreferenceTransition.capture(mapOf("lang" to "zh")))
        assertNotEquals(empty.prefs.raw,default.prefs.raw)
        assertTrue(BackupPreferenceTransition.verified(empty,default,Key.LANG,"zh",true))
        assertFalse(BackupPreferenceTransition.verified(empty,empty,Key.LANG,"zh",true))
        assertFalse(BackupPreferenceTransition.verified(empty,default,Key.LANG,"zh",false))
        val previous=checkNotNull(BackupPreferenceTransition.capture(mapOf("alarm_mode" to "vibrate")))
        val exact=checkNotNull(BackupPreferenceTransition.capture(mapOf("alarm_mode" to "vibrate","lang" to "en")))
        assertTrue(BackupPreferenceTransition.verified(previous,exact,Key.LANG,"en",true))
        val drift=checkNotNull(BackupPreferenceTransition.capture(mapOf("alarm_mode" to "notification","lang" to "en")))
        assertFalse(BackupPreferenceTransition.verified(previous,drift,Key.LANG,"en",true))
        val forged=BackupPreferenceTransition.Captured(Any(),exact.prefs)
        assertFalse(BackupPreferenceTransition.verified(previous,forged,Key.LANG,"en",true))
    }

    @Test fun malformedRawAndDetachedSnapshotFailClosed() {
        for (bad in listOf(mapOf("other" to "en"),mapOf("lang" to "EN"),
                mapOf("alarm_mode" to true),mapOf("lang" to null),mapOf(1 to "en"))) {
            assertNull(BackupPreferenceTransition.capture(bad))
        }
        val source=linkedMapOf("lang" to "en")
        val detached=checkNotNull(BackupPreferenceTransition.capture(source))
        source["lang"]="zh"
        assertEquals(Cell.Text("en"),detached.prefs.raw["lang"])
        try {
            @Suppress("UNCHECKED_CAST")
            (detached.prefs.raw as MutableMap<String, Cell>)["lang"]=Cell.Text("zh")
            fail("mutable witness")
        } catch (_:UnsupportedOperationException) { }
        assertNull(BackupPreferenceTransition.capture(oddMap(listOf("lang" to "en","alarm_mode" to "vibrate"),1)))
        assertNull(BackupPreferenceTransition.capture(oddMap(listOf("lang" to "en","lang" to "zh"),2)))
        assertNull(BackupPreferenceTransition.capture(oddMap(emptyList(),1)))
    }

    @Test fun iteratorFailuresDoNotBecomeValidDefaultAndCancellationPropagates() {
        assertNull(BackupPreferenceTransition.capture(throwingMap(IllegalStateException("synthetic"))))
        val cancellation=CancellationException("synthetic")
        try {
            BackupPreferenceTransition.capture(throwingMap(cancellation))
            fail("swallowed cancellation")
        } catch (seen:CancellationException) { assertSame(cancellation,seen) }
        val fatal=AssertionError("synthetic")
        try {
            BackupPreferenceTransition.capture(throwingMap(fatal))
            fail("swallowed fatal")
        } catch (seen:AssertionError) { assertSame(fatal,seen) }
    }

    private fun oddMap(rows:List<Pair<String,String>>,declared:Int):Map<String,String> =
        object:AbstractMap<String,String>() {
            override val entries:Set<Map.Entry<String,String>> = object:AbstractSet<Map.Entry<String,String>>() {
                override val size:Int = declared
                override fun iterator():Iterator<Map.Entry<String,String>> =
                    rows.map { pair -> object:Map.Entry<String,String> {
                        override val key=pair.first
                        override val value=pair.second
                    } }.iterator()
            }
        }

    private fun throwingMap(error:Throwable):Map<String,String> =
        object:AbstractMap<String,String>() {
            override val entries:Set<Map.Entry<String,String>> = object:AbstractSet<Map.Entry<String,String>>() {
                override val size:Int = 1
                override fun iterator():Iterator<Map.Entry<String,String>> = throw error
            }
        }
}
