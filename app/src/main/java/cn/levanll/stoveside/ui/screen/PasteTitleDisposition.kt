package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.domain.RecipePasteSession

internal data class PasteTitleDisposition(
    val candidate: String,
    val liveRule: String,
    val currentObservation: String,
    val longName: Boolean,
)

/** Presentation only: describe the editor's existing live isBlank() rule. */
internal fun pasteTitleDisposition(
    displayedDishName: String,
    preview: RecipePasteSession.Snapshot?,
    t: (String, String) -> String,
): PasteTitleDisposition? {
    val candidate = preview?.recipe?.name ?: return null
    val liveRule = t(
        "应用时，如果菜名为空或仅含空白字符，就采用下方预览名称；否则保留应用当时填写的菜名原文。",
        "When applying, a blank or whitespace-only dish name uses the exact preview name below. Otherwise the dish name entered at that time stays unchanged.",
    )
    val observation = when {
        displayedDishName.isBlank() -> t(
            "当前菜名为空或仅含空白字符。",
            "The dish name field is currently blank.",
        )
        displayedDishName == candidate -> t(
            "当前填写的菜名与预览名称完全相同。",
            "The entered dish name currently matches the preview name exactly.",
        )
        else -> t(
            "当前填写的菜名与预览名称不同（也可能是空白或大小写差异）。",
            "The entered dish name currently differs from the preview name (possibly only spaces or letter case).",
        )
    }
    // The length classification is for scrolling only, never truncation or
    // a claim about how the parser obtained this name.
    return PasteTitleDisposition(candidate, liveRule, observation, candidate.length > 24)
}
