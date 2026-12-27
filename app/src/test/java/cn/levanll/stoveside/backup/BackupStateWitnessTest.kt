package cn.levanll.stoveside.backup

import cn.levanll.stoveside.backup.BackupImportAdmission.LiveState
import cn.levanll.stoveside.backup.BackupStateWitness.Cell
import cn.levanll.stoveside.backup.BackupStateWitness.Fence
import cn.levanll.stoveside.backup.BackupStateWitness.Prefs
import cn.levanll.stoveside.backup.BackupStateWitness.Query
import cn.levanll.stoveside.backup.BackupStateWitness.Result
import cn.levanll.stoveside.backup.BackupStateWitness.Row
import com.google.gson.GsonBuilder
import org.junit.Assert.*
import org.junit.Test

class BackupStateWitnessTest {
    private fun r(vararg values: Any?): Row = Row(values.map {
        when (it) {
            is Long -> Cell.Integer(it)
            is Int -> Cell.Integer(it.toLong())
            is String -> Cell.Text(it)
            null -> Cell.Null
            is Cell -> it
            else -> error("bad synthetic cell")
        }
    })
    private val q = LiveState.QUIESCENT
    private fun columns(vararg fields: String): List<Row> = fields.mapIndexed { i, f ->
        val name = f.substringBefore(':')
        val type = if (f.contains(":text")) "TEXT" else "INTEGER"
        r(i, name, type, if (f.contains(":nullable")) 0 else 1, null, if (i == 0) 1 else 0)
    }

    private fun fixture(): MutableMap<String, List<Row>> {
        val names = listOf("recipes", "steps", "cooks", "cook_steps")
        val rows = mutableMapOf<String, List<Row>>()
        rows["user_version"] = listOf(r(1)); rows["foreign_keys"] = listOf(r(1))
        rows["integrity"] = listOf(r("ok")); rows["foreign_key_check"] = emptyList()
        val master = mutableListOf<Row>()
        for (n in names + listOf("sqlite_sequence", "room_master_table", "android_metadata")) {
            // Synthetic DDL witness; no actual SQLite/provider call.
            master.add(r("table", n, n, "CREATE TABLE $n (synthetic)"))
        }
        rows["room_identity"] = listOf(r(42, "a".repeat(32)))
        rows["info:recipes"] = columns("id","name:text","note:text","is_builtin","created_at","updated_at")
        rows["info:steps"] = columns("id","recipe_id","order_no","title:text","duration_sec","note:text")
        rows["info:cooks"] = columns("id","recipe_id","label:text","status:text","created_at","finished_at:nullable")
        rows["info:cook_steps"] = columns("id","cook_id","step_id","order_no","title:text","duration_sec","note:text",
            "status:text","started_at:nullable","due_at:nullable","finished_at:nullable")
        rows["fk:recipes"] = emptyList()
        rows["fk:steps"] = listOf(r(0,0,"recipes","recipe_id","id","NO ACTION","CASCADE","NONE"))
        rows["fk:cooks"] = listOf(r(0,0,"recipes","recipe_id","id","NO ACTION","CASCADE","NONE"))
        rows["fk:cook_steps"] = listOf(r(0,0,"cooks","cook_id","id","NO ACTION","CASCADE","NONE"))
        rows["indices:recipes"] = emptyList()
        fun index(table: String, suffix: String, order: Int, unique: Int, vararg fields: Pair<Int, String>) {
            val name = "index_" + table + "_" + suffix
            rows["indices:$table"] = rows["indices:$table"].orEmpty() + r(order,name,unique,"c",0)
            rows["index:$name"] = fields.mapIndexed { i, field -> r(i, field.first, field.second) }
            master.add(r("index",name,table,"CREATE INDEX $name ON $table (synthetic)"))
        }
        index("steps","recipe_id",0,0,1 to "recipe_id")
        index("steps","recipe_id_order_no",1,1,1 to "recipe_id",2 to "order_no")
        index("cooks","recipe_id",0,0,1 to "recipe_id")
        index("cooks","status",1,0,3 to "status")
        index("cook_steps","cook_id",0,0,1 to "cook_id")
        index("cook_steps","cook_id_order_no",1,1,1 to "cook_id",3 to "order_no")
        rows["master"] = master.sortedWith(compareBy({ (it.cells[0] as Cell.Text).value }, { (it.cells[1] as Cell.Text).value }))
        rows["sequence"] = listOf(r("cook_steps", 40),r("cooks", 30),r("recipes", 20),r("steps", 21))
        rows["rows:recipes"] = listOf(r(1,"青菜 🍳"," note\r\n",1,11,12))
        rows["rows:steps"] = listOf(r(2,1,0,"切",0,""),r(5,1,2,"炒",3723,"< & >"))
        rows["rows:cooks"] = listOf(r(3,1,"#1","done",20,30))
        rows["rows:cook_steps"] = listOf(r(4,3,99,0,"旧",59," changed ","done",20,25,26))
        return rows
    }
    private class Fake(
        val data: Map<String, List<Row>>,
        val prefsValue: Prefs = Prefs(emptyMap(), "zh", "sound_vibrate"),
        val fences: List<Fence>? = null,
        val closeOk: Boolean = true,
        val callbackCount: Int = 1,
    ) : BackupStateWitness.Source {
        val queries = mutableListOf<Query>()
        private val stable = Fence(Any(), true, true, true, LiveState.QUIESCENT)
        private var samples = 0
        override fun withCoherentRead(read: (BackupStateWitness.Session) -> Unit): Boolean {
            repeat(callbackCount) {
                read(object : BackupStateWitness.Session {
                    override fun fence(): Fence = fences?.get(samples++) ?: stable
                    override fun query(query: Query): List<Row> {
                        queries.add(query)
                        return data.getValue(query.label)
                    }
                    override fun prefs(): Prefs = prefsValue
                })
            }
            return closeOk
        }
    }
    private fun ready(fake: Fake = Fake(fixture())) = BackupStateWitness.capture(fake) as Result.Ready
    private fun hold(fake: Fake) { assertTrue(BackupStateWitness.capture(fake) is Result.Hold) }
    private fun wire(p: BackupFile) = GsonBuilder().create().toJson(p).toByteArray(Charsets.UTF_8)
    private fun digest(p: BackupFile) = BackupStateWitness.readbackProjectionSha256(BackupV1Decoder.decode(wire(p)))

    @Test fun actualTypedProjectionFromControlledFixedReadPlan() {
        val fake = Fake(fixture())
        val observed = ready(fake)
        val expected = BackupFile(
            exportedAt = 0,
            recipes = listOf(BackupRecipe(1,"青菜 🍳"," note\r\n",11,
                listOf(BackupStep(2,0,"切",0,""),BackupStep(5,2,"炒",3723,"< & >")))),
            cooks = listOf(BackupCook(3,1,"#1","done",20,30,
                listOf(BackupCookStep(99,0,"旧",59," changed ","done",20,25,26)))),
            settings = BackupSettings("zh"),
        )
        assertEquals(expected, observed.v1Projection)
        assertEquals(digest(expected), observed.baseline.v1ProjectionSha256)
        assertTrue(observed.baseline.typedStateSha256.matches(Regex("[0-9a-f]{64}")))
        assertEquals(q, observed.baseline.cookState)
        assertEquals(q, observed.baseline.timerState)
        assertEquals(BackupImportAdmission.TableSequence(1,20), observed.baseline.sequences.recipes)
        assertEquals(BackupImportAdmission.TableSequence(5,21), observed.baseline.sequences.steps)
        assertEquals(BackupImportAdmission.TableSequence(3,30), observed.baseline.sequences.cooks)
        assertEquals(BackupImportAdmission.TableSequence(4,40), observed.baseline.sequences.cookSteps)
        assertEquals(fixture().keys, fake.queries.map { it.label }.toSet())
        assertEquals(fake.queries.size, fake.queries.map { it.label }.distinct().size)
        assertTrue(fake.queries.all { it.sql.startsWith("SELECT ") || it.sql.startsWith("PRAGMA ") })
        assertEquals(observed.baseline, ready().baseline)
    }

    @Test fun legacyReadbackIgnoresExportTimeAndPresentationOrderOnly() {
        val observed = ready()
        val old = observed.v1Projection
        val reordered = old.copy(exportedAt = 1000, recipes = old.recipes.map { it.copy(steps = it.steps.reversed()) })
        assertEquals(observed.baseline.v1ProjectionSha256,digest(reordered))
        val changed = old.copy(recipes = old.recipes.map { it.copy(note = "note\r\n") })
        assertNotEquals(observed.baseline.v1ProjectionSha256,digest(changed))
        assertNull(BackupStateWitness.readbackProjectionSha256(BackupV1Decoder.decode("{}".toByteArray())))
        val emptyData = fixture().apply {
            listOf("rows:recipes","rows:steps","rows:cooks","rows:cook_steps","sequence").forEach { put(it,emptyList()) }
        }
        val empty = ready(Fake(emptyData))
        assertEquals(digest(BackupFile(exportedAt = 999)),empty.baseline.v1ProjectionSha256)
        assertTrue(empty.v1Projection.recipes.isEmpty())
    }

    @Test fun fullTypedDigestIncludesLossyLegacyFieldsSequencesAndRawPreferencePresence() {
        val b = ready().baseline
        val differences = listOf(
            fixture().apply { put("rows:recipes",listOf(r(1,"青菜 🍳"," note\r\n",0,11,12))) },
            fixture().apply { put("rows:recipes",listOf(r(1,"青菜 🍳"," note\r\n",1,11,13))) },
            fixture().apply { put("rows:cook_steps",listOf(r(6,3,99,0,"旧",59," changed ","done",20,25,26))) },
            fixture().apply { put("sequence",listOf(r("cook_steps",41),r("cooks",30),r("recipes",20),r("steps",21))) },
        )
        for (data in differences) {
            val changed = ready(Fake(data)).baseline
            assertNotEquals(b.typedStateSha256,changed.typedStateSha256)
            assertEquals(b.v1ProjectionSha256,changed.v1ProjectionSha256)
        }
        val explicit = ready(Fake(fixture(),Prefs(mapOf("lang" to Cell.Text("zh")), "zh","sound_vibrate"))).baseline
        assertNotEquals(b.typedStateSha256,explicit.typedStateSha256)
        assertEquals(b.v1ProjectionSha256,explicit.v1ProjectionSha256)
        val alarm = ready(Fake(fixture(),Prefs(mapOf("alarm_mode" to Cell.Text("vibrate")), "zh","vibrate"))).baseline
        assertNotEquals(b.typedStateSha256,alarm.typedStateSha256)
        assertEquals(b.v1ProjectionSha256,alarm.v1ProjectionSha256)
    }

    @Test fun exactSchemaWitnessAndForeignIntegrityChecks() {
        val b = ready().baseline
        val ddl = fixture().apply {
            put("master",getValue("master").map { row ->
                if (row.cells[1] == Cell.Text("recipes"))
                    Row(row.cells.dropLast(1) + Cell.Text("CREATE TABLE recipes (different raw DDL witness)")) else row
            })
        }
        val d = ready(Fake(ddl)).baseline
        assertNotEquals(b.typedStateSha256,d.typedStateSha256)
        assertEquals(b.v1ProjectionSha256,d.v1ProjectionSha256)
        for (bad in listOf(
            fixture().apply { put("user_version", listOf(r(2))) },
            fixture().apply { put("foreign_keys",listOf(r(0))) },
            fixture().apply { put("integrity",listOf(r("not ok"))) },
            fixture().apply { put("foreign_key_check",listOf(r("steps",2,"recipes",0))) },
            fixture().apply { put("room_identity",listOf(r(42,"unexpected"))) },
            fixture().apply { put("info:recipes",getValue("info:recipes").dropLast(1)) },
            fixture().apply { put("fk:steps",emptyList()) },
            fixture().apply { put("indices:steps",getValue("indices:steps").dropLast(1)) },
            fixture().apply { put("index:index_steps_recipe_id_order_no",listOf(r(0,2,"order_no"),r(1,1,"recipe_id"))) },
            fixture().apply { put("master",getValue("master") + r("trigger","unowned","recipes","CREATE TRIGGER unowned")) },
        )) hold(Fake(bad))
    }

    @Test fun storageClassIdentityAndSequenceMismatchFailClosed() {
        for (bad in listOf(
            fixture().apply { put("rows:recipes",listOf(r("1","R","",1,11,12))) },
            fixture().apply { put("rows:recipes",listOf(r(1,"R","",2,11,12))) },
            fixture().apply { put("rows:recipes",listOf(r(1,"R",Cell.Unsupported,1,11,12))) },
            fixture().apply { put("rows:steps",listOf(r(2,77,0,"S",0,""))) },
            fixture().apply { put("rows:cook_steps",listOf(r(4,77,99,0,"S",0,"","done",20,25,26))) },
            fixture().apply { put("rows:steps",listOf(r(2,1,0,"S",0,""),r(2,1,1,"S",0,""))) },
            fixture().apply { put("rows:steps",listOf(r(2,1,0,"S",0,""),r(5,1,0,"S",0,""))) },
            fixture().apply { put("sequence",getValue("sequence").filterNot { it.cells[0] == Cell.Text("steps") }) },
            fixture().apply { put("sequence",listOf(r("cook_steps",40),r("cooks",30),r("recipes",20),r("steps",1))) },
            fixture().apply { put("sequence",listOf(r("cook_steps",40),r("cooks",30),r("steps",21),r("steps",21))) },
        )) hold(Fake(bad))
        hold(Fake(fixture(),Prefs(mapOf("lang" to Cell.Integer(1)), "zh","sound_vibrate")))
        hold(Fake(fixture(),Prefs(mapOf("unknown" to Cell.Text("x")), "zh","sound_vibrate")))
        hold(Fake(fixture(),Prefs(mapOf("lang" to Cell.Text("en")), "zh","sound_vibrate")))
    }

    @Test fun unknownTimerOrOwnershipAndRunningCookOrPendingStepNeverProduceBaseline() {
        val f = Fence(Any(),true,true,true,q)
        for (bad in listOf(f.copy(timerState=LiveState.UNKNOWN),f.copy(timerState=LiveState.ACTIVE),
            f.copy(cookMutationExcluded=false),f.copy(timerAlarmMutationExcluded=false),f.copy(prefsMutationExcluded=false))) {
            hold(Fake(fixture(), fences = listOf(bad)))
        }
        hold(Fake(fixture(),fences=listOf(f,f.copy(epoch=Any()))))
        hold(Fake(fixture(),fences=listOf(f,f,f.copy(timerState=LiveState.UNKNOWN))))
        hold(Fake(fixture().apply { put("rows:cooks",listOf(r(3,1,"#1","running",20,null))) }))
        hold(Fake(fixture().apply { put("rows:cook_steps",listOf(r(4,3,99,0,"S",0,"","pending",null,null,null))) }))
        hold(Fake(fixture().apply { put("rows:cook_steps",listOf(r(4,3,99,0,"S",0,"","unknown",null,null,null))) }))
    }

    // Starts at one element. A size-optimized singleton copy may observe
    // size==1, read element zero, and silently ignore the newly added element.
    private class GrowOnCopy<T>(private val first: T, private val extra: T) : AbstractList<T>() {
        private var grown = false
        override val size: Int get() = if (grown) 2 else 1
        override fun get(index: Int): T {
            grown = true
            return when (index) { 0 -> first; 1 -> extra; else -> throw IndexOutOfBoundsException() }
        }
        override fun iterator(): Iterator<T> {
            grown = true
            return listOf(first, extra).iterator()
        }
    }

    private class Entry(override val key: String, override val value: Cell) : Map.Entry<String, Cell>

    private class GrowPrefs : AbstractMap<String, Cell>() {
        private var grown = false
        override val size: Int get() = if (grown) 2 else 1
        override val entries: Set<Map.Entry<String, Cell>>
            get() = object : AbstractSet<Map.Entry<String, Cell>>() {
                override val size: Int get() = if (grown) 2 else 1
                override fun iterator(): Iterator<Map.Entry<String, Cell>> {
                    grown = true
                    return listOf(
                        Entry("lang", Cell.Text("zh")),
                        Entry("unexpected", Cell.Text("extra")),
                    ).iterator()
                }
            }
    }

    private class DuplicatePrefs : AbstractMap<String, Cell>() {
        override val size: Int get() = 2
        override val entries: Set<Map.Entry<String, Cell>>
            get() = object : AbstractSet<Map.Entry<String, Cell>>() {
                override val size: Int get() = 2
                override fun iterator(): Iterator<Map.Entry<String, Cell>> =
                    listOf(Entry("lang", Cell.Text("zh")), Entry("lang", Cell.Text("zh"))).iterator()
            }
    }

    @Test fun singletonBusinessAndMetadataRowGrowthCannotDisappearDuringDetach() {
        val business = fixture().apply {
            put("rows:recipes", GrowOnCopy(getValue("rows:recipes").single(), r(7,"extra","",0,11,12)))
        }
        hold(Fake(business))
        // Original metadata row would have appeared exactly valid if extra
        // row were incorrectly dropped by the singleton copy.
        val metadata = fixture().apply {
            put("user_version", GrowOnCopy(r(1), r(2)))
        }
        hold(Fake(metadata))
        val singleColumn = fixture().apply {
            put("user_version", listOf(Row(GrowOnCopy(Cell.Integer(1), Cell.Integer(2)))))
        }
        hold(Fake(singleColumn))
        assertTrue(BackupStateWitness.capture(Fake(fixture())) is Result.Ready)
    }

    @Test fun singletonPreferenceGrowthDuplicateKeysAndMalformedIteratorReject() {
        hold(Fake(fixture(), Prefs(GrowPrefs(), "zh", "sound_vibrate")))
        hold(Fake(fixture(), Prefs(DuplicatePrefs(), "zh", "sound_vibrate")))

        val premature = object : AbstractList<Row>() {
            override val size: Int get() = 1
            override fun get(index: Int): Row = r(1)
            override fun iterator(): Iterator<Row> = emptyList<Row>().iterator()
        }
        hold(Fake(fixture().apply { put("user_version", premature) }))

        val malformed = object : AbstractList<Row>() {
            override val size: Int get() = 1
            override fun get(index: Int): Row = r(1)
            override fun iterator(): Iterator<Row> = object : Iterator<Row> {
                override fun hasNext(): Boolean = true
                override fun next(): Row = throw IllegalStateException("synthetic iterator failure")
            }
        }
        hold(Fake(fixture().apply { put("user_version", malformed) }))
    }

    @Test fun boundedReadAndCoherentCallbackCompletionRequired() {
        val data = fixture()
        hold(Fake(data, closeOk=false))
        hold(Fake(data, callbackCount=0))
        hold(Fake(data, callbackCount=2))
        hold(Fake(data.filterKeys { it != "rows:cooks" }))
        hold(Fake(fixture().apply {
            put("rows:recipes",List(BackupV1Decoder.MAX_ROWS+1) { r(1,"R","",1,11,12) })
        }))
        hold(Fake(fixture().apply {
            put("rows:recipes",listOf(r(1,"a".repeat(BackupV1Decoder.MAX_STRING+1),"",1,11,12)))
        }))
        hold(Fake(fixture().apply { put("rows:recipes",listOf(r(1,"\uD800","",1,11,12))) }))
    }
}
