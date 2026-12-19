package io.heapy.kotbusta.service

import io.heapy.kotbusta.ApplicationModule
import io.heapy.kotbusta.dao.LIVELIB_TOP_SOURCE
import io.heapy.kotbusta.dao.getFeaturedBooks
import io.heapy.kotbusta.database.TransactionType.READ_ONLY
import io.heapy.kotbusta.model.ImportJob.JobStatus.COMPLETED
import io.heapy.kotbusta.model.ImportJob.JobStatus.FAILED
import io.heapy.kotbusta.model.SearchQuery
import io.heapy.kotbusta.test.DatabaseExtension
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ImportJobServiceTest {
    @Test
    fun `import refreshes LiveLib against the new index even during a scheduled scrape`() = testApplication {
        val calls = AtomicInteger()
        val firstStarted = CompletableDeferred<Unit>()
        val finishFirst = CompletableDeferred<Unit>()
        val retryStarted = CompletableDeferred<Unit>()
        val nextScrape = CompletableDeferred<Unit>()
        externalServices {
            hosts("https://www.livelib.ru") {
                routing {
                    get("/books/top") {
                        when (calls.incrementAndGet()) {
                            1 -> {
                                val _ = firstStarted.complete(Unit)
                                finishFirst.await()
                                call.respondText("<html></html>")
                            }
                            2 -> call.respondText(liveLibPage())
                            3 -> {
                                val _ = retryStarted.complete(Unit)
                                call.respondText(liveLibPage(ids.take(1)), status = HttpStatusCode.ServiceUnavailable)
                            }
                            else -> {
                                val _ = nextScrape.complete(Unit)
                                call.respondText("<html></html>")
                            }
                        }
                    }
                }
            }
        }

        val app = installation()
        try {
            app.httpClient.setValue(client)
            app.bookSearchService.value.rebuildNow()
            app.initializeFeaturedBooksWorker()
            withTimeout(5_000) { firstStarted.await() }
            writeCatalog(app)

            val jobs = app.importJobService.value
            coroutineScope { assertTrue(jobs.startImport(this)) }
            assertEquals(COMPLETED, jobs.stats().status.load())
            assertEquals(1, calls.get(), "Only one scrape may be active at a time")
            val _ = finishFirst.complete(Unit)

            withTimeout(5_000) {
                while (featuredIds(app).isEmpty()) delay(10)
            }
            assertEquals(ids, featuredIds(app))
            assertEquals(2, calls.get())

            // Repeat the same import. A failed LiveLib request must leave the list visible.
            coroutineScope { assertTrue(jobs.startImport(this)) }
            withTimeout(5_000) { retryStarted.await() }
            assertEquals(COMPLETED, jobs.stats().status.load())
            assertEquals(3, calls.get())

            // The serial worker can only accept another scrape after handling the 503.
            app.featuredBooksWorker.value.requestRefresh()
            withTimeout(5_000) { nextScrape.await() }
            assertEquals(ids, featuredIds(app))
        } finally {
            val _ = finishFirst.complete(Unit)
            app.close()
        }
    }

    @Test
    fun `failed import skips indexing and a retry requests LiveLib only after indexing`() = runBlocking {
        val app = installation()
        try {
            val index = app.bookSearchService.value
            val events = mutableListOf<String>()
            val jobs = ImportJobService(
                booksDataPath = app.booksDataPath.value,
                inpxParser = app.inpxParser.value,
                bookSearchService = object : BookSearchService by index {
                    override suspend fun rebuildNow() {
                        index.rebuildNow()
                        events += "rebuilt"
                    }
                },
                requestFeaturedRefresh = { events += "refresh" },
            )

            coroutineScope { assertTrue(jobs.startImport(this)) }
            assertEquals(FAILED, jobs.stats().status.load())
            assertTrue(events.isEmpty())

            writeCatalog(app)
            coroutineScope { assertTrue(jobs.startImport(this)) }
            assertEquals(COMPLETED, jobs.stats().status.load())
            assertEquals(listOf("rebuilt", "refresh"), events)
        } finally {
            app.close()
        }
    }

    @Test
    fun `failed rebuild keeps the committed import and skips LiveLib`() = runBlocking {
        val app = installation()
        try {
            writeCatalog(app)
            var requested = false
            val jobs = ImportJobService(
                booksDataPath = app.booksDataPath.value,
                inpxParser = app.inpxParser.value,
                bookSearchService = object : BookSearchService by app.bookSearchService.value {
                    override suspend fun rebuildNow() = error("index unavailable")
                },
                requestFeaturedRefresh = { requested = true },
            )

            coroutineScope { assertTrue(jobs.startImport(this)) }
            assertEquals(COMPLETED, jobs.stats().status.load())
            assertEquals(ids.size, jobs.stats().booksAdded.load())
            assertTrue(jobs.stats().message.values.any { "index unavailable" in it })
            assertFalse(requested)
        } finally {
            app.close()
        }
    }

    @Test
    fun `disabled LiveLib still lets imports update search`() = runBlocking {
        val app = installation(intervalMs = 0)
        try {
            writeCatalog(app)
            app.initializeFeaturedBooksWorker()
            val jobs = app.importJobService.value
            coroutineScope { assertTrue(jobs.startImport(this)) }

            assertEquals(COMPLETED, jobs.stats().status.load())
            assertFalse(app.featuredBooksWorker.isInitialized)
            val hits = app.bookSearchService.value.search(SearchQuery("Lantern"))
            assertEquals(ids, hits.books.map { it.id }.sorted())
        } finally {
            app.close()
        }
    }

    private fun installation(intervalMs: Long = 86_400_000L) = DatabaseExtension.createApplicationModule(
        mapOf(
            "KOTBUSTA_EMBEDDING_MODEL_PATH" to "",
            "KOTBUSTA_FEATURED_WORKER_INTERVAL_MS" to intervalMs.toString(),
            "KOTBUSTA_FEATURED_WORKER_PAGE_COUNT" to "1",
            "KOTBUSTA_IMPORT_MAX_DROP_PERCENT" to "50", // Replace ten seeded books with five LiveLib titles.
        ),
    )

    private suspend fun featuredIds(app: ApplicationModule): List<Int> =
        app.transactionProvider.value.transaction(READ_ONLY) {
            getFeaturedBooks(LIVELIB_TOP_SOURCE, 40).map { it.id }
        }

    private val ids = (9001..9005).toList()

    private fun writeCatalog(app: ApplicationModule) {
        val data = ids.joinToString("\n") { id ->
            listOf("Reed,Anna", "fiction", "Lantern $id", "", "", "$id", "1024", "$id", "0", "fb2", "2024-01-01", "en")
                .joinToString("\u0004")
        }
        val inpx = app.booksDataPath.value.resolve("flibusta_fb2_local.inpx")
        ZipOutputStream(Files.newOutputStream(inpx)).use { zip ->
            zip.putNextEntry(ZipEntry("books.inp"))
            zip.write(data.toByteArray())
            zip.closeEntry()
        }
    }

    private fun liveLibPage(bookIds: List<Int> = ids) = bookIds.joinToString("\n") { id ->
        """
        <li class="book-item__item">
            <span class="book-item__title">Lantern $id</span>
            <span class="book-item__author">Anna Reed</span>
            <span class="book-item__rating">4.5</span>
        </li>
        """.trimIndent()
    }
}
