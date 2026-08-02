package pro.masterdoc.technologist

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class JobStoreReuseTest {
    @Test
    fun reusesQueuedOrRunningJobForSameDocument() {
        val jobs = TestDb.jobs()
        val first = jobs.create("org-1", "doc-1", "site-1", "asset-1")
        assertEquals(JobStatus.queued, first.status)
        val again = jobs.create("org-1", "doc-1", "site-1", "asset-1")
        assertEquals(first.id, again.id)
    }

    @Test
    fun createsNewJobAfterSucceededSoStaleDraftMapIsNotReused() {
        val jobs = TestDb.jobs()
        val first = jobs.create("org-1", "doc-1", "site-1", "asset-1")
        jobs.update(first.id) {
            it.copy(status = JobStatus.succeeded, draftMapId = "map-gone-after-restart")
        }
        val second = jobs.create("org-1", "doc-1", "site-1", "asset-1")
        assertNotEquals(first.id, second.id)
        assertEquals(JobStatus.queued, second.status)
        assertEquals(null, second.draftMapId)
    }
}
