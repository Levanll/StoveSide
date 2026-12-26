package cn.levanll.stoveside.ui.screen

/** The ID orders collisions only; it is never rendered or included in an action label. */
internal data class CookTitleIdentity(val id: Long, val recipeName: String, val label: String)
internal data class CookTitlePosition(val ordinal: Int, val total: Int)
internal data class CookDisplayIdentity(val title: String, val collisionBadge: String?, val actionContext: String)

/** Preserve the existing visible title exactly, including user-provided text. */
internal fun cookVisibleTitle(recipeName: String, label: String): String = "$recipeName $label"

/**
 * Relative display-only positions within the currently shown set. Urgency sorting
 * must not change a position. A position may change when the shown set changes;
 * it is not a persistent identifier or a rewrite of the saved instance label.
 */
internal fun duplicateCookTitlePositions(cooks: List<CookTitleIdentity>): Map<Long, CookTitlePosition> {
    // Malformed duplicate IDs cannot be disambiguated reliably. The production
    // list is keyed by the primary key; do not invent misleading positions.
    if (cooks.map { it.id }.toSet().size != cooks.size || cooks.any { it.id <= 0L }) return emptyMap()
    return buildMap {
        cooks.groupBy { cookVisibleTitle(it.recipeName, it.label) }.values.forEach { group ->
            if (group.size > 1) {
                group.sortedBy { it.id }.forEachIndexed { index, cook ->
                    put(cook.id, CookTitlePosition(index + 1, group.size))
                }
            }
        }
    }
}

internal fun cookDisplayIdentity(
    recipeName: String,
    label: String,
    position: CookTitlePosition?,
    translate: (String, String) -> String,
): CookDisplayIdentity {
    val title = cookVisibleTitle(recipeName, label)
    val badge = position?.let {
        translate("同名流程（当前显示 ${it.ordinal}/${it.total}）", "Same label (shown ${it.ordinal}/${it.total})")
    }
    // An all-blank title is unchanged visually, but icon actions still need
    // a meaningful description. The relative badge is a separate visual line.
    val contextName = title.ifBlank { translate("未命名烹饪流程", "Unnamed cooking session") }
    val context = if (badge == null) contextName else translate("$contextName；$badge", "$contextName; $badge")
    return CookDisplayIdentity(title, badge, context)
}

internal fun cookDeleteDescription(
    identity: CookDisplayIdentity,
    translate: (String, String) -> String,
): String = translate("删除烹饪流程：${identity.actionContext}", "Delete cooking session: ${identity.actionContext}")

internal data class CookStepIconDescriptions(val start: String, val pause: String, val done: String)

internal fun cookStepIconDescriptions(
    identity: CookDisplayIdentity,
    orderNo: Int,
    translate: (String, String) -> String,
): CookStepIconDescriptions {
    val ordinal = orderNo.toLong() + 1L
    val context = identity.actionContext
    return CookStepIconDescriptions(
        start = translate("开始第 ${ordinal} 步：$context", "Start step ${ordinal}: $context"),
        pause = translate("暂停第 ${ordinal} 步：$context", "Pause step ${ordinal}: $context"),
        done = translate("完成第 ${ordinal} 步：$context", "Complete step ${ordinal}: $context"),
    )
}
