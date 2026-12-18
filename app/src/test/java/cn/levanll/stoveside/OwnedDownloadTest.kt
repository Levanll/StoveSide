package cn.levanll.stoveside

import cn.levanll.stoveside.update.publishOwnedDownload
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OwnedDownloadTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun canceledAtIoHandoffDeletesNewFileWithoutPublishingOrTouchingOlderFile() = runBlocking {
        val older = temp.newFile("previous.apk").apply { writeText("previous synthetic bytes") }
        val fresh = File(temp.root, "new.apk")
        val published = AtomicBoolean(false)
        lateinit var job: Job
        job = launch(start = CoroutineStart.LAZY) {
            publishOwnedDownload(
                create = { fresh.apply { check(createNewFile()) } },
                fill = { file ->
                    file.writeText("synthetic bytes, not an APK")
                    // Cancel after successful fill but before withContext returns to publication.
                    job.cancel()
                    true
                },
                publish = { _, _ ->
                    published.set(true)
                    true
                },
            )
        }
        job.start()
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(published.get())
        assertFalse(fresh.exists())
        assertEquals("previous synthetic bytes", older.readText())
    }

    @Test
    fun onlySuccessfulPublicationKeepsTheNewOwnedFile() = runBlocking {
        for (accepted in listOf(false, true)) {
            val fresh = File(temp.root, "$accepted.apk")
            publishOwnedDownload(
                create = { fresh.apply { check(createNewFile()) } },
                fill = { it.writeText("synthetic bytes"); accepted },
                publish = { file, eligible ->
                    assertEquals(fresh, file)
                    eligible
                },
            )
            assertEquals(accepted, fresh.exists())
        }
    }
}
