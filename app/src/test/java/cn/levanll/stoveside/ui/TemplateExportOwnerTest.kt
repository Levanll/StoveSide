package cn.levanll.stoveside.ui

import cn.levanll.stoveside.data.TemplateCaptureFailure
import cn.levanll.stoveside.data.TemplateCaptureResult
import cn.levanll.stoveside.domain.templates.TemplateLimits
import org.junit.Assert.*
import org.junit.Test

class TemplateExportOwnerTest {
    private class Harness {
        data class Write(val id: Any, val uri: String, val bytes: ByteArray)
        inner class Picker(val key: String, val callback: (String?) -> Unit) : TemplatePickerLauncher {
            var launches = 0
            var unregisters = 0
            var name = ""
            override fun launch(name: String) {
                launches++
                this.name = name
                onLaunch?.invoke(this)
            }
            override fun unregister() { unregisters++ }
        }
        val pickers = mutableListOf<Picker>()
        val writes = mutableListOf<Write>()
        var onRegister: ((Picker) -> Unit)? = null
        var onLaunch: ((Picker) -> Unit)? = null
        var presentations = mutableListOf<TemplateExportView>()
        val owner = TemplateExportOwner<String>(
            access = TestDocumentExportAccess(),
            publish = { presentations.add(it) },
            validUri = { it.startsWith("content://synthetic/") },
            register = { key, callback ->
                Picker(key, callback).also { pickers.add(it); onRegister?.invoke(it) }
            },
            write = { id, uri, bytes -> writes.add(Write(id, uri, bytes.copyOf())) },
        )

        fun prepare(bytes: ByteArray = byteArrayOf(1, 2, 3)): Any {
            val id = checkNotNull(owner.beginCapture())
            owner.captured(id, TemplateCaptureResult.Ready(bytes, 1))
            return id
        }

        fun phase(expected: TemplateExportPhase) = assertEquals(expected, owner.view.phase)
    }

    @Test fun invalidAndEmptyNoPickerAndNoWrite() {
        val h = Harness()
        listOf(
            TemplateCaptureResult.Empty to TemplateExportPhase.Empty,
            TemplateCaptureResult.StorageUnconfirmed to TemplateExportPhase.StorageUnconfirmed,
            TemplateCaptureResult.Rejected(TemplateCaptureFailure.COUNT_LIMIT) to TemplateExportPhase.Limit,
            TemplateCaptureResult.Rejected(TemplateCaptureFailure.INVALID_STRUCTURE) to TemplateExportPhase.Invalid,
            TemplateCaptureResult.Ready(byteArrayOf(), 1) to TemplateExportPhase.Invalid,
            TemplateCaptureResult.Ready(byteArrayOf(1), 0) to TemplateExportPhase.Invalid,
            TemplateCaptureResult.Ready(ByteArray(TemplateLimits.MAX_BYTES + 1), 1) to TemplateExportPhase.Invalid,
        ).forEach { (result, phase) ->
            h.owner.captured(checkNotNull(h.owner.beginCapture()), result)
            h.phase(phase)
            h.owner.choose()
        }
        assertTrue(h.pickers.isEmpty() && h.writes.isEmpty())
    }

    @Test fun readySnapshotImmutableExplicitAndSingleWrite() {
        val h = Harness()
        val bytes = byteArrayOf(1, 2, 3)
        val id = h.prepare(bytes)
        bytes.fill(9)
        assertNull(h.owner.beginCapture())
        assertTrue(h.pickers.isEmpty())
        h.owner.choose()
        h.owner.choose()
        assertEquals(1, h.pickers.size)
        val picker = h.pickers.single()
        assertTrue(picker.name.matches(Regex("stoveside-next-recipes-templates-[0-9]{8}-[0-9]{6}\\.json")))
        assertEquals(1, picker.launches)
        picker.callback("content://synthetic/new")
        picker.callback("content://synthetic/duplicate")
        h.phase(TemplateExportPhase.Writing)
        assertNull(h.owner.beginCapture())
        assertEquals(1, picker.unregisters)
        assertSame(id, h.writes.single().id)
        assertArrayEquals(byteArrayOf(1, 2, 3), h.writes.single().bytes)
        h.owner.written(id, true)
        h.phase(TemplateExportPhase.Written)
        h.owner.written(id, false)
        h.phase(TemplateExportPhase.Written)
    }

    @Test fun canceledCaptureAndLateCallbackCannotAffectNewRequest() {
        val h = Harness()
        val aCapture = checkNotNull(h.owner.beginCapture())
        var canceled = 0
        h.owner.attachCaptureCancellation(aCapture) { canceled++ }
        h.owner.cancelUnchosen()
        val a = h.prepare()
        h.owner.captured(aCapture, TemplateCaptureResult.Empty)
        h.phase(TemplateExportPhase.Ready)
        assertEquals(1, canceled)
        h.owner.choose()
        val first = h.pickers.single()
        h.owner.cancelUnchosen()
        h.phase(TemplateExportPhase.Unconfirmed)
        val b = h.prepare(byteArrayOf(8))
        h.owner.choose()
        val second = h.pickers.last()
        assertNotEquals(first.key, second.key)
        first.callback("content://synthetic/stale")
        h.owner.written(a, true)
        h.phase(TemplateExportPhase.AwaitingDocument)
        assertTrue(h.writes.isEmpty())
        second.callback("content://synthetic/current")
        assertSame(b, h.writes.single().id)
        assertArrayEquals(byteArrayOf(8), h.writes.single().bytes)
        assertEquals(1, first.unregisters)
        assertEquals(1, second.unregisters)
    }

    @Test fun staleVisibleButtonCannotChooseCancelOrPrepareReplacement() {
        val h = Harness()
        h.prepare()
        val oldReady = h.owner.view
        h.owner.cancelUnchosen(oldReady)
        val oldCanceled = h.owner.view
        h.prepare(byteArrayOf(7))
        h.owner.choose(oldReady)
        h.owner.cancelUnchosen(oldReady)
        assertNull(h.owner.beginCapture(oldCanceled))
        h.phase(TemplateExportPhase.Ready)
        assertTrue(h.pickers.isEmpty())
        h.owner.choose(h.owner.view)
        assertEquals(1, h.pickers.size)
    }

    @Test fun synchronousRegisterCallbackRejectedBeforeLaunch() {
        val h = Harness()
        h.prepare()
        h.onRegister = { it.callback("content://synthetic/notLaunched") }
        h.owner.choose()
        h.phase(TemplateExportPhase.Unconfirmed)
        assertEquals(0, h.pickers.single().launches)
        assertEquals(1, h.pickers.single().unregisters)
        assertTrue(h.writes.isEmpty())
    }

    @Test fun synchronousLaunchCallbackConsumedOnceEvenIfLaunchThenThrows() {
        val h = Harness()
        val id = h.prepare()
        h.onLaunch = {
            it.callback("content://synthetic/new")
            it.callback("content://synthetic/duplicate")
            throw IllegalStateException("synthetic")
        }
        h.owner.choose()
        h.phase(TemplateExportPhase.Writing)
        assertEquals(1, h.pickers.single().unregisters)
        assertEquals(1, h.writes.size)
        h.owner.written(id, false)
        h.phase(TemplateExportPhase.Unconfirmed)
    }

    @Test fun registerAndLaunchExceptionsNoResurrection() {
        val h = Harness()
        h.prepare()
        h.onRegister = { throw IllegalStateException("register") }
        h.owner.choose()
        h.phase(TemplateExportPhase.Unconfirmed)
        val first = h.pickers.single()
        h.onRegister = null
        h.prepare()
        h.onLaunch = { throw IllegalStateException("launch") }
        h.owner.choose()
        h.phase(TemplateExportPhase.Unconfirmed)
        val second = h.pickers.last()
        assertEquals(1, second.unregisters)
        first.callback("content://synthetic/old")
        second.callback("content://synthetic/old2")
        assertTrue(h.writes.isEmpty())
    }

    @Test fun nullAndMalformedUriNoWrite() {
        val h = Harness()
        h.prepare()
        h.owner.choose()
        h.pickers.last().callback(null)
        h.phase(TemplateExportPhase.Canceled)
        h.prepare()
        h.owner.choose()
        h.pickers.last().callback("file:///synthetic")
        h.phase(TemplateExportPhase.Unconfirmed)
        assertTrue(h.writes.isEmpty())
        assertTrue(h.pickers.all { it.unregisters == 1 })
    }

    @Test fun disposeDuringRegisterAndRecreatedOwnerRejectOldCallback() {
        val a = Harness()
        a.prepare()
        a.onRegister = { a.owner.dispose() }
        a.owner.choose()
        val old = a.pickers.single()
        assertEquals(0, old.launches)
        assertEquals(1, old.unregisters)
        val b = Harness()
        b.prepare()
        b.owner.choose()
        assertNotEquals(old.key, b.pickers.single().key)
        old.callback("content://synthetic/old")
        assertTrue(a.writes.isEmpty() && b.writes.isEmpty())
        b.phase(TemplateExportPhase.AwaitingDocument)
    }

    @Test fun chosenWriteSurvivesTabExitButDisposalCancelsAndSuppressesResult() {
        val h = Harness()
        val id = h.prepare()
        h.owner.choose()
        h.pickers.single().callback("content://synthetic/new")
        var canceled = 0
        h.owner.attachWriteCancellation(id) { canceled++ }
        h.owner.cancelUnchosen()
        h.phase(TemplateExportPhase.Writing)
        assertEquals(0, canceled)
        h.owner.dispose()
        assertEquals(1, canceled)
        val presentations = h.presentations.size
        h.owner.written(id, true)
        assertEquals(presentations, h.presentations.size)
        assertNull(h.owner.beginCapture())
    }
}
