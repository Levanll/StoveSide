package cn.levanll.stoveside.qa

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import cn.levanll.stoveside.BuildConfig
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.ui.screen.RecipeStepsDialog
import cn.levanll.stoveside.ui.theme.StoveTheme

/** Debug-only isolated component host. Never initialize MainActivity or its timer flow. */
class RecipeSumQaActivity : ComponentActivity() {
    private class Visit(val recipe: Recipe)
    private var shown by mutableStateOf<Visit?>(null)

    internal fun select(recipe: Recipe) {
        check(BuildConfig.DEBUG && shown == null && !isFinishing && !isDestroyed &&
            lifecycle.currentState == Lifecycle.State.RESUMED)
        shown = Visit(recipe)
    }

    internal fun currentRecipeId(): Long? = shown?.recipe?.id

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        check(BuildConfig.DEBUG && packageName == "cn.levanll.stoveside")
        setContent {
            StoveTheme {
                Text("QA_COMPONENT_HOST")
                val visit = shown
                if (visit != null) key(visit) {
                    RecipeStepsDialog(visit.recipe, StoveApp.instance.repository::stepsOf) {
                        if (shown === visit) shown = null
                    }
                }
            }
        }
    }
}
