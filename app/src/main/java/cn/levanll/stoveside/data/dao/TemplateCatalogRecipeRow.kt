package cn.levanll.stoveside.data.dao

/** Keep persisted metadata as Long until the bounded catalog mapper verifies it. */
data class TemplateCatalogRecipeRow(
    val id: Long,
    val createdAt: Long,
    val updatedAt: Long,
    val builtin: Long,
    val name: String,
    val note: String,
)
