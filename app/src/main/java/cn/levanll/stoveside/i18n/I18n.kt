package cn.levanll.stoveside.i18n

import android.content.Context
import cn.levanll.stoveside.backup.BackupPreferenceTransition.Key
import cn.levanll.stoveside.backup.OriginalOrdinaryPreferenceWriter
import kotlinx.coroutines.Job
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 应用内语言。
 *
 * 为什么不用系统 Locale：用户明确要求"切了以后下次启动还是这个语言"，
 * 与手机系统语言解耦才可预测；SharedPreferences 存一个枚举值即可。
 */
object I18n {
    enum class Lang { ZH, EN }

    private const val PREF = "stoveside_prefs"
    private const val KEY_LANG = "lang"

    @Volatile private var prefs: android.content.SharedPreferences? = null
    private data class Initialized(val owner: Context, val prefs: android.content.SharedPreferences)
    @Volatile private var initialized: Initialized? = null

    /** Reference-only witness from a completed init by the exact application. */
    internal fun peekExistingPreferences(owner: Context): android.content.SharedPreferences? {
        val observed = initialized ?: return null
        return observed.prefs.takeIf { observed.owner === owner && it === prefs && initialized === observed }
    }

    var lang by mutableStateOf(Lang.ZH)
        private set

    fun init(ctx: Context) {
        initialized = null
        val owner = ctx.applicationContext
        val p = owner.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        prefs = p
        lang = if (p.getString(KEY_LANG, "zh") == "en") Lang.EN else Lang.ZH
        initialized = Initialized(owner,p)
    }

    fun set(target: Lang) {
        lang = target
        prefs?.edit()?.putString(KEY_LANG, if (target == Lang.EN) "en" else "zh")?.apply()
    }

    /** Inactive until the whole original import/ordinary setter cutover. */
    internal fun setOwned(target: Lang, report: (OriginalOrdinaryPreferenceWriter.Status) -> Unit): Job? =
        OriginalOrdinaryPreferenceWriter.submit(Key.LANG, if (target == Lang.EN) "en" else "zh",
            publish = { lang = target }, report = report)

    /** Only the exact physically verified imported-language publication. */
    internal fun publishImportedVerified(publication:cn.levanll.stoveside.backup.OriginalImportActor.LanguagePublication):Boolean {
        val raw=cn.levanll.stoveside.backup.OriginalImportActor.consumeLanguagePublication(publication) ?: return false
        lang=if(raw=="en") Lang.EN else Lang.ZH
        return true
    }

    fun toggle(): Lang {
        set(if (lang == Lang.ZH) Lang.EN else Lang.ZH)
        return lang
    }

    /** t("中文字面量", "English literal")，代码里就地双语，避免两套资源文件错位。 */
    fun t(zh: String, en: String): String = if (lang == Lang.ZH) zh else en
}
