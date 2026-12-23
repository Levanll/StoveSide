package cn.levanll.stoveside.data.dao

/** Projection for template export only; local IDs are never written to the wire. */
data class TemplateExportRecipeRow(val id: Long, val name: String, val note: String)

data class TemplateExportStepRow(
    val id: Long,
    val recipeId: Long,
    val orderNo: Long,
    val title: String,
    val durationSec: Long,
    val note: String,
)
