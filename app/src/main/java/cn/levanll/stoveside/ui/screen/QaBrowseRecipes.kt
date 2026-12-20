package cn.levanll.stoveside.ui.screen

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cn.levanll.stoveside.data.entity.Recipe

internal object QaBrowseRecipes {
    const val COOK_LIST = "qa_cook_list"
    const val RECIPE_LIST = "qa_recipe_list"
    const val SEARCH = "qa_recipe_search"
    const val BROWSE = "qa_browse_recipes"
    fun chip(id: Long) = "qa_quick_recipe_$id"
    var rows by mutableStateOf<List<Recipe>>(emptyList())
}
