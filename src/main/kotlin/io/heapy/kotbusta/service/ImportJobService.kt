package io.heapy.kotbusta.service

import io.heapy.kotbusta.model.ImportJob.JobStatus
import io.heapy.kotbusta.model.ImportJob.JobStatus.AWAITING_CONFIRMATION
import io.heapy.kotbusta.model.ImportJob.JobStatus.CANCELLED
import io.heapy.kotbusta.model.ImportJob.JobStatus.COMPLETED
import io.heapy.kotbusta.model.ImportJob.JobStatus.FAILED
import io.heapy.kotbusta.model.ImportJob.JobStatus.RUNNING
import io.heapy.kotbusta.model.ImportStats
import io.heapy.kotbusta.parser.InpxParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.file.Path
import kotlin.time.Clock

class ImportJobService(
    private val booksDataPath: Path,
    private val inpxParser: InpxParser,
    private val bookSearchService: BookSearchService,
    private val requestFeaturedRefresh: (() -> Unit)? = null,
) {
    @Volatile
    private var current = ImportStats()

    fun stats(): ImportStats = current

    @Synchronized
    fun startImport(applicationScope: CoroutineScope): Boolean {
        if (!applicationScope.isActive) return false
        when (current.status.load()) {
            RUNNING, AWAITING_CONFIRMATION -> return false
            else -> Unit
        }
        val job = ImportStats()
        current = job
        launchJob(applicationScope, job) {
            val review = inpxParser.importOrReview(booksDataPath, job)
            if (review == null) {
                COMPLETED
            } else {
                job.review.store(review)
                job.addMessage("Confirm catalog replacement: ${review.previousBooks} → ${review.incomingBooks} books.")
                AWAITING_CONFIRMATION
            }
        }
        return true
    }

    @Synchronized
    fun resolveReview(applicationScope: CoroutineScope, id: String, approve: Boolean): Boolean {
        val job = current
        if (!applicationScope.isActive || job.status.load() != AWAITING_CONFIRMATION) return false
        val review = job.review.load()?.takeIf { it.id == id } ?: return false
        job.review.store(null)
        launchJob(applicationScope, job) {
            inpxParser.resolveReview(review, approve)
            if (approve) COMPLETED else CANCELLED
        }
        return true
    }

    private fun launchJob(scope: CoroutineScope, job: ImportStats, action: suspend () -> JobStatus) {
        job.status.store(RUNNING)
        scope.launch(Dispatchers.IO) {
            val result = try {
                action()
            } catch (e: CancellationException) {
                job.status.store(CANCELLED)
                throw e
            } catch (e: Exception) {
                job.addMessage("Error importing data: ${e.message}", e)
                FAILED
            }
            when (result) {
                AWAITING_CONFIRMATION -> {
                    job.status.store(result)
                    return@launch
                }
                CANCELLED -> job.addMessage("Staged import discarded. The live catalog was preserved.")
                COMPLETED -> job.addMessage("Import completed successfully. Rebuilding the Lucene index.")
                else -> Unit
            }
            try {
                if (result == COMPLETED) rebuildAfterImport(job)
            } finally {
                job.completedAt.store(Clock.System.now())
                job.status.store(result)
            }
        }.invokeOnCompletion { error ->
            if (error is CancellationException) {
                val _ = job.status.compareAndSet(RUNNING, CANCELLED)
            }
        }
    }

    suspend fun startDataImport(jobStats: ImportStats) {
        inpxParser.parseAndImport(booksDataPath, jobStats)
    }

    private suspend fun rebuildAfterImport(jobStats: ImportStats) {
        // The catalog has committed. LiveLib must match against the new index,
        // even if another rebuild was already running when the import finished.
        try {
            bookSearchService.rebuildNow()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            jobStats.addMessage("Catalog imported, but Lucene index rebuild failed: ${e.message}", e)
            return
        }

        requestFeaturedRefresh?.let { refresh ->
            refresh()
            jobStats.addMessage("Lucene index rebuilt. LiveLib refresh requested.")
        }
    }
}
