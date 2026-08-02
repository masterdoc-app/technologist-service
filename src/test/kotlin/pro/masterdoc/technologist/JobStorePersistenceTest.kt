package pro.masterdoc.technologist

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class JobStorePersistenceTest {
    @Test
    fun jobSurvivesStoreRecreationAndCoalescesOnlyInFlight() {
        val firstStore = TestDb.jobs()
        val first = firstStore.create("org-persistence", "doc-persistence", "site-1", "asset-1")
        assertEquals(first.id, TestDb.persistedJobs().getById(first.id).id)

        val coalesced = TestDb.persistedJobs().create("org-persistence", "doc-persistence", "site-1", "asset-1")
        assertEquals(first.id, coalesced.id)

        TestDb.persistedJobs().update(first.id) { it.copy(status = JobStatus.succeeded, draftMapId = "map-1") }
        val replacement = TestDb.persistedJobs().create("org-persistence", "doc-persistence", "site-1", "asset-1")
        assertNotEquals(first.id, replacement.id)
        assertEquals(JobStatus.queued, replacement.status)
    }
}
