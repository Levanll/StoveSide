package cn.levanll.stoveside.ui.screen

/** Identity of one copied cooking step, independent of template, text or timer changes. */
internal data class StepReaderKey(val rowId: Long, val cookId: Long, val templateStepId: Long)

/** One read-only expansion per cook card. No state is persisted. */
internal fun toggleStepReader(current: StepReaderKey?, target: StepReaderKey): StepReaderKey? =
    if (current == target) null else target
