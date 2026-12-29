package cn.levanll.stoveside.backup

import android.content.Context
import android.database.Cursor
import android.net.Uri
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.i18n.I18n
import com.google.gson.GsonBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.CodingErrorAction
import java.util.concurrent.CancellationException

/** Legacy v1 export remains available during active cooking; no destructive import/fallback. */
class BackupService(private val context:Context) {
    data class ExportReport(val recipes:Int,val safelyRestorable:Boolean)
    private data class OwnedStep(val parent:Long,val value:BackupStep)
    private data class OwnedCookStep(val parent:Long,val value:BackupCookStep)
    private val gson=GsonBuilder().setPrettyPrinting().create()

    internal suspend fun exportTo(uri:Uri,ticket:BackupRuntimeBridge.ExportTicket):Result<ExportReport> {
        val language=if(I18n.lang==I18n.Lang.EN) "en" else "zh"
        return withContext(Dispatchers.IO) {
            try {
                check(uri.scheme=="content" && !uri.authority.isNullOrBlank())
                val app=StoveApp.instance
                val runtime=app.backupRuntime
                runtime.requireExportWriter(ticket)
                check(context.applicationContext===app && runtime.noOriginalImportClaim())
                val db=checkNotNull(StoveDatabase.peekExistingOpen())
                runtime.exportBeforePhysical(ticket)
                val payload=db.withTransaction {
                    runtime.requireExportWriter(ticket)
                    check(StoveDatabase.peekExistingOpen()===db && db.inTransaction())
                    val sql=db.openHelper.writableDatabase
                    check(sql.inTransaction())
                    val value=buildPayload(sql,language)
                    check(StoveDatabase.peekExistingOpen()===db && db.openHelper.writableDatabase===sql && sql.inTransaction())
                    value
                }
                runtime.exportPhysicalDrained(ticket)
                currentCoroutineContext().ensureActive()
                check(StoveDatabase.peekExistingOpen()===db && app.backupRuntime.noOriginalImportClaim())
                val bytes=encode(payload)
                val decoded=BackupV1Decoder.decode(bytes)
                val safe=decoded is BackupV1Decoder.Result.Admitted || decoded is BackupV1Decoder.Result.Empty
                currentCoroutineContext().ensureActive()
                runtime.requireExportWriter(ticket)
                check(runtime.noOriginalImportClaim())
                runtime.exportBeforePhysical(ticket)
                val out=checkNotNull(app.contentResolver.openOutputStream(uri))
                val io=currentCoroutineContext()
                closeOnce(out, onClosed={runtime.exportPhysicalDrained(ticket)}) { stream ->
                    runtime.requireExportWriter(ticket);io.ensureActive();stream.write(bytes)
                    runtime.requireExportWriter(ticket);io.ensureActive();stream.flush()
                }
                currentCoroutineContext().ensureActive()
                Result.success(ExportReport(payload.recipes.size,safe))
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { Result.failure(IllegalStateException("export_unconfirmed")) }
        }
    }

    private class Bounds {
        var rows=0
        var bytes=0L
        fun row(){ check(++rows<=BackupV1Decoder.MAX_ROWS) }
        fun text(value:String):String {
            check(value.length<=BackupV1Decoder.MAX_STRING)
            bytes+=value.toByteArray(Charsets.UTF_8).size.toLong()
            check(bytes<=BackupV1Decoder.MAX_BYTES)
            return value
        }
    }
    private fun Cursor.number(i:Int):Long { check(getType(i)==Cursor.FIELD_TYPE_INTEGER); return getLong(i) }
    private fun Cursor.int(i:Int):Int = number(i).also { check(it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) }.toInt()
    private fun Cursor.text(i:Int,b:Bounds):String { check(getType(i)==Cursor.FIELD_TYPE_STRING); return b.text(getString(i)) }
    private fun Cursor.optional(i:Int):Long? = if(getType(i)==Cursor.FIELD_TYPE_NULL) null else number(i)

    private fun <T> rows(sql:SupportSQLiteDatabase,query:String,columns:Int,bounds:Bounds,read:(Cursor)->T):List<T> =
        closeOnce(sql.query(query)) { c ->
            check(c.columnCount==columns)
            val result=ArrayList<T>()
            while(c.moveToNext()) { bounds.row(); result.add(read(c)) }
            result
        }

    private fun buildPayload(sql:SupportSQLiteDatabase,language:String):BackupFile {
        val b=Bounds()
        val recipes=rows(sql,"SELECT id,name,note,created_at FROM recipes ORDER BY updated_at DESC",4,b) {
            BackupRecipe(it.number(0),it.text(1,b),it.text(2,b),it.number(3))
        }
        val steps=rows(sql,"SELECT recipe_id,id,order_no,title,duration_sec,note FROM steps ORDER BY recipe_id,order_no",6,b) {
            OwnedStep(it.number(0),BackupStep(it.number(1),it.int(2),it.text(3,b),it.int(4),it.text(5,b)))
        }.groupBy { it.parent }
        val cooks=rows(sql,"SELECT id,recipe_id,label,status,created_at,finished_at FROM cooks ORDER BY created_at",6,b) {
            BackupCook(it.number(0),it.number(1),it.text(2,b),it.text(3,b),it.number(4),it.optional(5))
        }
        val cookSteps=rows(sql,"SELECT cook_id,step_id,order_no,title,duration_sec,note,status,started_at,due_at,finished_at FROM cook_steps ORDER BY cook_id,order_no",10,b) {
            OwnedCookStep(it.number(0),BackupCookStep(it.number(1),it.int(2),it.text(3,b),it.int(4),
                it.text(5,b),it.text(6,b),it.optional(7),it.optional(8),it.optional(9)))
        }.groupBy { it.parent }
        val recipeIds=recipes.map { it.id }.toSet()
        val cookIds=cooks.map { it.id }.toSet()
        check(steps.keys.all { it in recipeIds } && cookSteps.keys.all { it in cookIds })
        return BackupFile(recipes=recipes.map { it.copy(steps=steps[it.id].orEmpty().map { s->s.value }) },
            cooks=cooks.map { it.copy(steps=cookSteps[it.id].orEmpty().map { s->s.value }) },
            settings=BackupSettings(language))
    }

    private fun encode(payload:BackupFile):ByteArray {
        val buffer=ByteArrayOutputStream()
        val bounded=object:OutputStream(){
            override fun write(value:Int){ check(buffer.size()<BackupV1Decoder.MAX_BYTES);buffer.write(value) }
            override fun write(bytes:ByteArray,off:Int,len:Int){
                check(len>=0 && len<=BackupV1Decoder.MAX_BYTES-buffer.size())
                buffer.write(bytes,off,len)
            }
        }
        val encoder=Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        closeOnce(OutputStreamWriter(bounded,encoder)) { gson.toJson(payload,it) }
        return buffer.toByteArray()
    }

    private fun rank(t:Throwable)=when { t !is Exception->3;t is CancellationException->2;else->1 }
    private fun <C:Closeable,T> closeOnce(resource:C,onClosed:()->Unit={},body:(C)->T):T{
        val result=runCatching { body(resource) }
        val close=runCatching { resource.close();onClosed() }.exceptionOrNull()
        val failure=result.exceptionOrNull()
        if(close!=null && (failure==null || rank(close)>rank(failure))) throw close
        if(failure!=null) throw failure
        return result.getOrThrow()
    }
}
