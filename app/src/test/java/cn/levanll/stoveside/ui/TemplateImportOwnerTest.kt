package cn.levanll.stoveside.ui

import cn.levanll.stoveside.data.TemplateAppendReceipt
import cn.levanll.stoveside.data.TemplateAppendResult
import cn.levanll.stoveside.domain.templates.CatalogTemplate
import cn.levanll.stoveside.domain.templates.CatalogTemplateStep
import cn.levanll.stoveside.domain.templates.RecipeTemplate
import cn.levanll.stoveside.domain.templates.TemplateAppendPlanner
import cn.levanll.stoveside.domain.templates.TemplateBundle
import cn.levanll.stoveside.domain.templates.TemplatePlanResult
import cn.levanll.stoveside.domain.templates.TemplateStep
import org.junit.Assert.*
import org.junit.Test

class TemplateImportOwnerTest {
    private val template = RecipeTemplate("Soup", "", listOf(TemplateStep("Stir", 0, "")))
    private fun receipt(duplicate: Boolean = false): TemplateAppendReceipt {
        val catalog = if (duplicate) listOf(CatalogTemplate(1, 1, 1, false, "Soup", "",
            listOf(CatalogTemplateStep(2, 0, "Stir", 0, "")))) else emptyList()
        val plan = (TemplateAppendPlanner.preview(TemplateBundle(listOf(template)), catalog) as TemplatePlanResult.Preview).plan
        return TemplateAppendReceipt(Any(), plan)
    }

    private class Work(val request: TemplateImportRequest, val token: Any = Any()) {
        var canceled = 0
    }

    private class Fixture {
        val keys = mutableListOf<String>()
        val callbacks = mutableListOf<(TemplateImportPick<String>) -> Unit>()
        val views = mutableListOf<TemplateImportView>()
        val reads = mutableListOf<Work>()
        val appendCalls = mutableListOf<Pair<Work, TemplateAppendReceipt>>()
        var launches = 0
        var unregisters = 0
        var synchronousRegister: TemplateImportPick<String>? = null
        var synchronousLaunch: TemplateImportPick<String>? = null
        var registerThrows = false
        var launchThrows = false
        var unregisterThrows = false
        var readThrowsBeforeAttach = false
        var readThrowsAfterAttach = false
        var onPublish: ((TemplateImportView) -> Unit)? = null
        lateinit var owner: TemplateImportOwner<String>

        init {
            owner = TemplateImportOwner(
                publish = { views.add(it); onPublish?.invoke(it) },
                validUri = { it.startsWith("content:") },
                register = { key, callback ->
                    keys.add(key)
                    callbacks.add(callback)
                    synchronousRegister?.let(callback)
                    if (registerThrows) throw IllegalStateException()
                    object : TemplateImportPickerLauncher {
                        override fun launch() {
                            launches++
                            synchronousLaunch?.let(callback)
                            if (launchThrows) throw IllegalStateException()
                        }
                        override fun unregister() {
                            unregisters++
                            if (unregisterThrows) throw IllegalStateException()
                        }
                    }
                },
                read = { id, _ ->
                    if (readThrowsBeforeAttach) throw IllegalStateException()
                    val work = Work(id)
                    reads.add(work)
                    assertTrue(owner.attachWorkerCancellation(id, TemplateImportWork.Read, work.token) { work.canceled++ })
                    if (readThrowsAfterAttach) throw IllegalStateException()
                },
                append = { id, receipt ->
                    val work = Work(id)
                    appendCalls.add(work to receipt)
                    assertTrue(owner.attachWorkerCancellation(id, TemplateImportWork.Append, work.token) { work.canceled++ })
                },
            )
        }
        fun choose() = owner.choose(owner.view)
        fun deliver(result: TemplateImportPick<String> = TemplateImportPick.Selected("content:synthetic")) = callbacks.last()(result)
        fun preview(receipt: TemplateAppendReceipt) {
            val w = reads.last()
            owner.completeRead(w.request, w.token, TemplateImportReadOutcome.Preview(receipt))
        }
    }

    @Test fun explicitChoicePreviewThenSeparateExactConfirmOnce() {
        val f = Fixture()
        val initial = f.owner.view
        assertTrue(f.callbacks.isEmpty())
        f.owner.confirm(initial)
        assertTrue(f.appendCalls.isEmpty())
        f.choose()
        val awaiting = f.owner.view
        f.owner.choose(initial)
        assertEquals(1, f.launches)
        f.deliver()
        f.deliver()
        assertEquals(1, f.reads.size)
        assertEquals(1, f.unregisters)
        val r = receipt()
        f.preview(r)
        val preview = f.owner.view
        assertEquals(TemplateImportPhase.Preview, preview.phase)
        assertEquals(1, preview.addCount)
        assertEquals("Soup", preview.entries.single().template.name)
        f.owner.confirm(awaiting)
        assertTrue(f.appendCalls.isEmpty())
        f.owner.confirm(preview)
        f.owner.confirm(preview)
        assertEquals(1, f.appendCalls.size)
        assertSame(r, f.appendCalls.single().second)
        val w = f.appendCalls.single().first
        f.owner.completeAppend(w.request, w.token, TemplateAppendResult.Committed(1, 0))
        assertEquals(TemplateImportNotice.AppendFinished(TemplateAppendResult.Committed(1, 0)), f.owner.view.notice)
        assertFalse(w.request.isCurrent())
    }

    @Test fun zeroAddCannotConfirmAndCancellationReleasesPreview() {
        val f = Fixture()
        f.choose(); f.deliver(); f.preview(receipt(true))
        assertEquals(0, f.owner.view.addCount)
        assertEquals(1, f.owner.view.skipCount)
        f.owner.confirm(f.owner.view)
        assertTrue(f.appendCalls.isEmpty())
        val id = f.reads.single().request
        f.owner.cancel()
        assertFalse(id.isCurrent())
        assertEquals(TemplateImportNotice.Canceled, f.owner.view.notice)
    }

    @Test fun canceledRejectedAndInvalidUriNeverRead() {
        for (result in listOf(TemplateImportPick.Canceled, TemplateImportPick.Rejected, TemplateImportPick.Selected("file:bad"))) {
            val f = Fixture()
            f.choose(); f.deliver(result)
            assertTrue(f.reads.isEmpty())
            assertTrue(f.appendCalls.isEmpty())
            assertEquals(1, f.unregisters)
            assertEquals(if (result == TemplateImportPick.Canceled) TemplateImportNotice.Canceled else TemplateImportNotice.PickerRejected,
                f.owner.view.notice)
        }
    }

    @Test fun synchronousRegisterResultRejectedAndStaleHandleUnregistered() {
        val f = Fixture()
        f.synchronousRegister = TemplateImportPick.Selected("content:bad")
        f.choose()
        assertEquals(0, f.launches)
        assertEquals(1, f.unregisters)
        assertTrue(f.reads.isEmpty())
        assertEquals(TemplateImportNotice.PickerRejected, f.owner.view.notice)
    }

    @Test fun synchronousLaunchResultAcceptedExactlyOnceEvenIfLaunchThrows() {
        val f = Fixture()
        f.synchronousLaunch = TemplateImportPick.Selected("content:good")
        f.launchThrows = true
        f.unregisterThrows = true
        f.choose()
        assertEquals(1, f.reads.size)
        assertEquals(TemplateImportPhase.Reading, f.owner.view.phase)
        f.deliver()
        assertEquals(1, f.reads.size)
    }

    @Test fun registerAndLaunchFailureNeverStartRead() {
        for (registration in listOf(true, false)) {
            val f = Fixture()
            f.registerThrows = registration
            f.launchThrows = !registration
            f.choose()
            assertEquals(TemplateImportNotice.PickerUnavailable, f.owner.view.notice)
            assertTrue(f.reads.isEmpty())
            assertEquals(if (registration) 0 else 1, f.launches)
        }
    }

    @Test fun oldCallbacksViewsAndCompletionsCannotAffectNewRequest() {
        val f = Fixture()
        f.choose()
        val oldAwaiting = f.owner.view
        val oldCallback = f.callbacks.single()
        f.owner.cancel()
        f.choose()
        assertNotEquals(f.keys[0], f.keys[1])
        oldCallback(TemplateImportPick.Selected("content:old"))
        f.owner.cancel(oldAwaiting)
        assertTrue(f.reads.isEmpty())
        f.deliver()
        val oldWork = f.reads.single()
        f.owner.cancel()
        assertEquals(TemplateImportPhase.StoppingRead, f.owner.view.phase)
        f.choose()
        assertEquals(2, f.launches)
        f.owner.completeRead(oldWork.request, Any(), TemplateImportReadOutcome.Preview(receipt()))
        assertEquals(TemplateImportPhase.StoppingRead, f.owner.view.phase)
        f.owner.completeRead(oldWork.request, oldWork.token, TemplateImportReadOutcome.Preview(receipt()))
        assertEquals(TemplateImportNotice.Canceled, f.owner.view.notice)
        f.choose(); f.deliver()
        f.owner.completeRead(oldWork.request, oldWork.token, TemplateImportReadOutcome.Preview(receipt()))
        assertEquals(TemplateImportPhase.Reading, f.owner.view.phase)
        assertEquals(2, f.reads.size)
    }

    @Test fun stopAppendWaitsForExactWorkerCompletionAndSuppressesCommittedResult() {
        val f = Fixture()
        f.choose(); f.deliver(); f.preview(receipt())
        f.owner.confirm(f.owner.view)
        val work = f.appendCalls.single().first
        f.owner.cancel()
        assertFalse(work.request.isCurrent())
        assertEquals(1, work.canceled)
        assertEquals(TemplateImportPhase.StoppingAppend, f.owner.view.phase)
        f.choose()
        assertEquals(1, f.launches)
        f.owner.completeAppend(work.request, Any(), TemplateAppendResult.Committed(1, 0))
        assertEquals(TemplateImportPhase.StoppingAppend, f.owner.view.phase)
        f.owner.completeAppend(work.request, work.token, TemplateAppendResult.Committed(1, 0))
        assertEquals(TemplateImportNotice.AppendUnconfirmed, f.owner.view.notice)
        f.choose()
        assertEquals(2, f.launches)
    }

    @Test fun reentrantCancelDuringReadingOrConfirmingPublicationStartsNoWorker() {
        val f = Fixture()
        f.onPublish = { if (it.phase == TemplateImportPhase.Reading) f.owner.cancel(it) }
        f.choose(); f.deliver()
        assertTrue(f.reads.isEmpty())
        assertEquals(TemplateImportNotice.Canceled, f.owner.view.notice)
        f.onPublish = { if (it.phase == TemplateImportPhase.Confirming) f.owner.cancel(it) }
        f.choose(); f.deliver(); f.preview(receipt())
        f.owner.confirm(f.owner.view)
        assertTrue(f.appendCalls.isEmpty())
        assertEquals(TemplateImportNotice.AppendUnconfirmed, f.owner.view.notice)
    }

    @Test fun reentrantStoppingCompletionAndNewJobNeverCancelsNewJob() {
        val f = Fixture()
        f.choose(); f.deliver()
        val old = f.reads.single()
        f.onPublish = { view ->
            if (view.phase == TemplateImportPhase.StoppingRead) {
                f.owner.completeRead(old.request, old.token, TemplateImportReadOutcome.Interrupted)
                f.choose()
                f.deliver()
            }
        }
        f.owner.cancel()
        val newer = f.reads.last()
        assertEquals(2, f.reads.size)
        assertEquals(1, old.canceled)
        assertEquals(0, newer.canceled)
        assertFalse(old.request.isCurrent())
        assertTrue(newer.request.isCurrent())
        assertEquals(TemplateImportPhase.Reading, f.owner.view.phase)
    }

    @Test fun workerStartFailureBeforeAttachEndsAfterAttachWaitsAndDisposeRevokes() {
        val f = Fixture()
        f.readThrowsBeforeAttach = true
        f.choose(); f.deliver()
        assertEquals(TemplateImportNotice.ReadFailed, f.owner.view.notice)
        f.readThrowsBeforeAttach = false
        f.readThrowsAfterAttach = true
        f.choose(); f.deliver()
        val work = f.reads.single()
        assertEquals(TemplateImportPhase.StoppingRead, f.owner.view.phase)
        assertEquals(1, work.canceled)
        assertFalse(work.request.isCurrent())
        val count = f.views.size
        f.owner.dispose()
        f.owner.completeRead(work.request, work.token, TemplateImportReadOutcome.Preview(receipt()))
        assertEquals(count, f.views.size)
        f.owner.choose(f.owner.view)
        assertEquals(2, f.launches)
    }
}
