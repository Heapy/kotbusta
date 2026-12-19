package io.heapy.kotbusta.parser

import io.heapy.kotbusta.ApplicationModule
import io.heapy.kotbusta.dao.FeaturedBookInsert
import io.heapy.kotbusta.dao.LIVELIB_TOP_SOURCE
import io.heapy.kotbusta.dao.getFeaturedBooks
import io.heapy.kotbusta.dao.replaceFeaturedBooks
import io.heapy.kotbusta.database.TransactionProvider
import io.heapy.kotbusta.database.TransactionType.READ_ONLY
import io.heapy.kotbusta.database.TransactionType.READ_WRITE
import io.heapy.kotbusta.database.useTx
import io.heapy.kotbusta.jooq.tables.references.AUTHORS
import io.heapy.kotbusta.jooq.tables.references.BOOK_AUTHORS
import io.heapy.kotbusta.jooq.tables.references.BOOK_GENRES
import io.heapy.kotbusta.jooq.tables.references.BOOKS
import io.heapy.kotbusta.jooq.tables.references.BOOK_ENRICHMENT
import io.heapy.kotbusta.jooq.tables.references.FEATURED_BOOKS
import io.heapy.kotbusta.jooq.tables.references.GENRES
import io.heapy.kotbusta.model.ImportJob.JobStatus
import io.heapy.kotbusta.model.ImportStats
import io.heapy.kotbusta.model.SearchQuery
import io.heapy.kotbusta.service.ImportJobService
import io.heapy.kotbusta.test.DatabaseExtension
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.time.Instant

@ExtendWith(DatabaseExtension::class)
class InpxParserTest {
    @Test
    fun `empty unusable and mostly malformed archives never replace the catalog`(app: ApplicationModule) = runBlocking {
        val tx = app.transactionProvider.value
        val dir = app.booksDataPath.value
        val index = app.bookSearchService.value
        index.rebuildNow()
        val builtAt = index.status().lastSuccessfulBuild
        val valid = rawBookLine(book(9001, "Survivor"))
        var refreshes = 0
        val jobs = ImportJobService(dir, app.inpxParser.value, index) { refreshes++ }
        val cases = listOf(
            listOf("collection.info" to listOf("metadata")),
            listOf("empty.inp" to emptyList()),
            listOf("bad.inp" to listOf("invalid", "invalid")),
            listOf("zero.inp" to listOf(rawBookLine(book(0, "Invalid ID")))),
            listOf("unindexable.inp" to (-9..0).map { rawBookLine(book(it, "Invalid ID $it")) }),
            listOf("deleted.inp" to listOf(rawBookLine(book(9001, "Removed").copy(deleted = true)))),
            listOf("mixed.inp" to listOf("invalid", valid, "invalid")),
            listOf("ok.inp" to listOf(valid), "bad.inp" to listOf("invalid")),
        )
        for (entries in cases) {
            writeRawInpxEntries(dir, entries)
            coroutineScope { assertTrue(jobs.startImport(this)) }
            assertEquals(JobStatus.FAILED, jobs.stats().status.load(), entries.toString())
            assertEquals(10, tx.transaction(READ_ONLY) { useTx { it.fetchCount(BOOKS) } })
            assertEquals(0, stagingTableCount(tx))
            assertEquals(builtAt, index.status().lastSuccessfulBuild)
        }
        assertEquals(0, refreshes)
        assertEquals(10L, index.search(SearchQuery("")).total)
    }

    @Test
    fun `mixed case INP extension and exactly twenty percent decrease need no review`(app: ApplicationModule) = runBlocking {
        val tx = app.transactionProvider.value
        val dir = app.booksDataPath.value
        writeInpxEntries(dir, listOf("Books.INP" to (9001..9008).map { book(it, "Title $it") }))
        app.inpxParser.value.parseAndImport(dir, ImportStats())
        assertEquals(8, countSynthetic(tx))
        assertEquals("Books", archivePathForBook(tx, 9001))
    }

    @Test
    fun `large decrease uses unique IDs and confirmation applies only the reviewed snapshot`(
        app: ApplicationModule,
    ) = runBlocking {
        val tx = app.transactionProvider.value
        val dir = app.booksDataPath.value
        val index = app.bookSearchService.value
        var refreshes = 0
        val jobs = ImportJobService(dir, app.inpxParser.value, index) { refreshes++ }
        writeInpx(dir, List(12) { book(9001, "Reviewed $it") })
        coroutineScope { assertTrue(jobs.startImport(this)) }
        val review = checkNotNull(jobs.stats().review.load())
        assertEquals(JobStatus.AWAITING_CONFIRMATION, jobs.stats().status.load())
        assertEquals(10, review.previousBooks)
        assertEquals(1, review.incomingBooks)
        assertEquals(1, jobs.stats().booksAdded.load())
        assertEquals(0, countSynthetic(tx))
        assertEquals(0, refreshes)
        assertFalse(index.status().available)
        assertFalse(jobs.startImport(this))
        assertFalse(jobs.resolveReview(this, "stale", approve = true))
        writeInpx(dir, listOf(book(9002, "Changed on disk")))
        coroutineScope {
            assertTrue(jobs.resolveReview(this, review.id, approve = true))
            assertFalse(jobs.resolveReview(this, review.id, approve = true))
        }
        assertEquals(JobStatus.COMPLETED, jobs.stats().status.load())
        assertEquals(listOf("Reviewed 11"), syntheticTitles(tx))
        assertEquals(1, refreshes)
        assertEquals(1L, index.search(SearchQuery("Reviewed")).total)
        assertEquals(0, stagingTableCount(tx))
    }

    @Test
    fun `discarding a review or changing the live count leaves the old catalog in place`(app: ApplicationModule) =
        runBlocking {
            val tx = app.transactionProvider.value
            val dir = app.booksDataPath.value
            val jobs = app.importJobService.value
            writeInpx(dir, listOf(book(9001, "Review me")))
            coroutineScope { assertTrue(jobs.startImport(this)) }
            val first = checkNotNull(jobs.stats().review.load())
            coroutineScope { assertTrue(jobs.resolveReview(this, first.id, approve = false)) }
            assertEquals(JobStatus.CANCELLED, jobs.stats().status.load())
            assertEquals(0, stagingTableCount(tx))
            assertEquals(10, tx.transaction(READ_ONLY) { useTx { it.fetchCount(BOOKS) } })
            coroutineScope { assertTrue(jobs.startImport(this)) }
            val second = checkNotNull(jobs.stats().review.load())
            assertFalse(jobs.resolveReview(this, first.id, approve = true))
            tx.transaction(READ_WRITE) { useTx { val _ = it.execute("DELETE FROM BOOKS WHERE ID = 1") } }
            coroutineScope { assertTrue(jobs.resolveReview(this, second.id, approve = true)) }
            assertEquals(JobStatus.FAILED, jobs.stats().status.load())
            assertEquals(9, tx.transaction(READ_ONLY) { useTx { it.fetchCount(BOOKS) } })
            assertEquals(0, countSynthetic(tx))
            assertEquals(0, stagingTableCount(tx))
        }

    @Test
    fun `a fresh service clears abandoned staging tables but preserves other import data`(app: ApplicationModule) =
        runBlocking {
            val tx = app.transactionProvider.value
            val dir = app.booksDataPath.value
            val jobs = app.importJobService.value
            writeInpx(dir, listOf(book(9001, "Only one")))
            coroutineScope { assertTrue(jobs.startImport(this)) }
            val review = checkNotNull(jobs.stats().review.load())
            assertEquals(6, stagingTableCount(tx))
            tx.transaction(READ_WRITE) {
                useTx { dsl ->
                    val _ = dsl.execute("CREATE TABLE IMPORT_HISTORY AS SELECT 'keep me' AS label")
                }
            }
            val restarted = ImportJobService(dir, app.inpxParser.value, app.bookSearchService.value)
            assertFalse(restarted.resolveReview(this, review.id, approve = true))
            writeInpx(dir, (9001..9010).map { book(it, "Fresh $it") })
            coroutineScope { assertTrue(restarted.startImport(this)) }
            assertEquals(JobStatus.COMPLETED, restarted.stats().status.load())
            assertEquals(1, stagingTableCount(tx))
            tx.transaction(READ_ONLY) {
                useTx { dsl -> assertEquals("keep me", dsl.fetchValue("SELECT label FROM IMPORT_HISTORY")) }
            }
        }

    @Test
    fun `import refuses destructive foreign keys introduced after startup`(app: ApplicationModule) = runBlocking {
        val tx = app.transactionProvider.value
        tx.transaction(READ_WRITE) {
            useTx { dsl ->
                dsl.execute("CREATE TABLE local_notes (book_id REFERENCES books ON DELETE CASCADE)")
                val _ = dsl.execute("INSERT INTO local_notes SELECT id FROM books")
            }
        }
        val dir = app.booksDataPath.value
        writeInpx(dir, (1..10).map { book(9000 + it, "Changed $it") })
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking { app.inpxParser.value.parseAndImport(dir, ImportStats()) }
        }
        assertTrue(failure.message.orEmpty().contains("local_notes"), failure.message)
        tx.transaction(READ_ONLY) {
            useTx { dsl ->
                assertEquals(10, dsl.fetchCount(BOOKS))
                assertEquals(10, dsl.fetchValue("SELECT COUNT(*) FROM local_notes"))
            }
        }
        assertEquals(0, countSynthetic(tx))
        assertEquals(0, stagingTableCount(tx))
    }

    @Test
    fun `import replaces live catalog and is idempotent`(applicationModule: ApplicationModule) = runBlocking {
        val tx = applicationModule.transactionProvider.value
        val parser = tinyCatalogParser(applicationModule)
        val booksDir = Files.createTempDirectory("inpx-test-")
        val stats = ImportStats()

        writeInpx(booksDir, listOf(book(9001, "Alpha"), book(9002, "Beta"), book(9003, "Gamma")))
        parser.parseAndImport(booksDir, stats)

        assertEquals(3, countSynthetic(tx))
        assertEquals(1, stats.inpFilesTotal.load())
        assertEquals(1, stats.inpFilesProcessed.load())
        assertEquals(null, stats.currentInpFile.load())
        val firstSnapshot = syntheticTitles(tx)

        parser.parseAndImport(booksDir, ImportStats())
        assertEquals(firstSnapshot, syntheticTitles(tx))
        assertEquals(3, countSynthetic(tx))
    }

    @Test
    fun `refresh keeps LiveLib ratings only for unchanged books`(
        applicationModule: ApplicationModule,
    ) = runBlocking {
        val tx = applicationModule.transactionProvider.value
        val parser = tinyCatalogParser(applicationModule)
        val booksDir = applicationModule.booksDataPath.value
        val original = (1..7).map { book(9000 + it, "Title $it") }
        writeInpx(booksDir, original)
        parser.parseAndImport(booksDir, ImportStats())

        tx.transaction(READ_WRITE) {
            replaceFeaturedBooks(
                source = LIVELIB_TOP_SOURCE,
                fetchedAt = Instant.parse("2026-03-01T10:00:00Z"),
                items = original.mapIndexed { rank, book ->
                    FeaturedBookInsert(book.id, book.title, book.author, 5.0 - rank * 0.25, rank + 1)
                },
            )
        }

        suspend fun snapshot() = tx.transaction(READ_ONLY) {
            useTx { dsl ->
                dsl.selectFrom(FEATURED_BOOKS)
                    .orderBy(FEATURED_BOOKS.SOURCE_RANK)
                    .fetch()
                    .map { it.intoMap() }
            }
        }

        val before = snapshot()
        assertEquals(7, before.size)
        parser.parseAndImport(booksDir, ImportStats())
        assertEquals(before, snapshot())

        writeInpx(booksDir, original.take(5) + book(9006, "Different title") + book(9008, "New book"))
        parser.parseAndImport(booksDir, ImportStats())
        assertEquals(before.take(5), snapshot())
        val featured = tx.transaction(READ_ONLY) {
            getFeaturedBooks(LIVELIB_TOP_SOURCE, limit = 40)
        }
        assertEquals((9001..9005).toList(), featured.map { it.id })
        assertEquals(listOf(5.0, 4.75, 4.5, 4.25, 4.0), featured.map { it.rating })
    }

    @Test
    fun `removed books disappear while enrichment survives`(
        applicationModule: ApplicationModule,
    ) = runBlocking {
        val tx = applicationModule.transactionProvider.value
        val parser = tinyCatalogParser(applicationModule)
        val booksDir = Files.createTempDirectory("inpx-test-")

        writeInpx(booksDir, listOf(book(9001, "Alpha"), book(9002, "Beta"), book(9003, "Gamma")))
        parser.parseAndImport(booksDir, ImportStats())
        insertEnrichment(tx, bookId = 9002, annotation = "Keep this enrichment")

        writeInpx(booksDir, listOf(book(9001, "Alpha"), book(9003, "Gamma")))
        parser.parseAndImport(booksDir, ImportStats())

        assertFalse(bookExists(tx, 9002))
        assertTrue(bookExists(tx, 9001))
        assertTrue(bookExists(tx, 9003))
        assertEquals("Keep this enrichment", enrichmentAnnotation(tx, 9002))

        writeInpx(booksDir, listOf(book(9001, "Alpha"), book(9002, "Beta"), book(9003, "Gamma")))
        parser.parseAndImport(booksDir, ImportStats())
        assertTrue(bookExists(tx, 9002))
        assertEquals("Keep this enrichment", enrichmentAnnotation(tx, 9002))
    }

    @Test
    fun `duplicate book ids prefer archive range metadata across inp files`(
        applicationModule: ApplicationModule,
    ) = runBlocking {
        val tx = applicationModule.transactionProvider.value
        val parser = tinyCatalogParser(applicationModule)
        val booksDir = Files.createTempDirectory("inpx-test-")

        writeInpxEntries(
            booksDir,
            listOf(
                "f.fb2-8990-8999.inp" to listOf(
                    book(9001, "Out of range first", author = "First,Author", genre = "first"),
                ),
                "f.fb2-9001-9003.inp" to listOf(
                    book(9001, "In range later", author = "Later,Author", genre = "later"),
                    book(9002, "Draft", author = "Draft,Author", genre = "draft"),
                    book(9002, "Beta"),
                    book(9003, "In range first", author = "Canonical,Author", genre = "canonical"),
                ),
                "f.fb2-9004-9005.inp" to listOf(
                    book(9003, "Out of range later", author = "Wrong,Author", genre = "wrong"),
                ),
            ),
        )
        parser.parseAndImport(booksDir, ImportStats())

        assertEquals(listOf("In range later", "Beta", "In range first"), syntheticTitles(tx))
        assertEquals("f.fb2-9001-9003", archivePathForBook(tx, 9001))
        assertEquals("f.fb2-9001-9003", archivePathForBook(tx, 9003))
        assertEquals(listOf("Later Author"), authorsForBook(tx, 9001))
        assertEquals(listOf("later"), genresForBook(tx, 9001))
        assertEquals(listOf("Canonical Author"), authorsForBook(tx, 9003))
        assertEquals(listOf("canonical"), genresForBook(tx, 9003))
        assertEquals(3, countSynthetic(tx))
        assertEquals(0, stagingTableCount(tx))
    }

    @Test
    fun `failed staging load leaves live catalog unchanged`(
        applicationModule: ApplicationModule,
    ) = runBlocking {
        val tx = applicationModule.transactionProvider.value
        val parser = tinyCatalogParser(applicationModule)
        val booksDir = Files.createTempDirectory("inpx-test-")

        writeInpx(booksDir, listOf(book(9001, "Alpha"), book(9002, "Beta")))
        parser.parseAndImport(booksDir, ImportStats())
        val before = syntheticTitles(tx)

        Files.writeString(booksDir.resolve("flibusta_fb2_local.inpx"), "not a zip")

        assertThrows(Exception::class.java) {
            runBlocking {
                parser.parseAndImport(booksDir, ImportStats())
            }
        }

        assertEquals(before, syntheticTitles(tx))
        assertEquals(0, stagingTableCount(tx))
    }

    @Test
    fun `import aborts after one hundred sequential invalid book records`(
        applicationModule: ApplicationModule,
    ) = runBlocking {
        val tx = applicationModule.transactionProvider.value
        val parser = tinyCatalogParser(applicationModule)
        val booksDir = Files.createTempDirectory("inpx-test-")

        writeInpx(booksDir, listOf(book(9001, "Alpha"), book(9002, "Beta")))
        parser.parseAndImport(booksDir, ImportStats())
        val before = syntheticTitles(tx)

        val stats = ImportStats()
        writeRawInpxEntries(booksDir, listOf("bad.inp" to List(100) { "not enough fields" }))

        val error = assertThrows(Exception::class.java) {
            runBlocking {
                parser.parseAndImport(booksDir, stats)
            }
        }

        assertTrue(error.message!!.contains("100 sequential invalid book records"))
        assertEquals(100, stats.bookErrors.load())
        assertEquals(100, stats.sequentialBookErrors.load())
        assertEquals(1, stats.inpFilesTotal.load())
        assertEquals(0, stats.inpFilesProcessed.load())
        assertEquals(null, stats.currentInpFile.load())
        assertEquals(before, syntheticTitles(tx))
        assertEquals(0, stagingTableCount(tx))
    }

    @Test
    fun `sequential invalid book streak resets between inp files`(
        applicationModule: ApplicationModule,
    ) = runBlocking {
        val tx = applicationModule.transactionProvider.value
        val parser = tinyCatalogParser(applicationModule)
        val booksDir = Files.createTempDirectory("inpx-test-")
        val invalidLines = List(60) { "not enough fields" }
        val valid = (9001..9120).map { rawBookLine(book(it, "Valid $it")) }

        writeRawInpxEntries(
            booksDir,
            listOf(
                "a-first.inp" to valid.take(60) + invalidLines,
                "b-second.inp" to invalidLines + valid.drop(60),
            ),
        )

        parser.parseAndImport(booksDir, ImportStats())

        assertEquals(120, countSynthetic(tx))
        assertEquals(0, stagingTableCount(tx))
    }

    // These parser fixtures intentionally replace the ten seeded books with just two or three.
    private fun tinyCatalogParser(app: ApplicationModule) =
        InpxParser(app.transactionProvider.value, app.timeService.value, maxDropPercent = 100)

    private data class InpBook(
        val id: Int,
        val title: String,
        val author: String = "Author,Test",
        val genre: String = "fiction",
        val deleted: Boolean = false,
    )

    private fun book(
        id: Int,
        title: String,
        author: String = "Author,Test",
        genre: String = "fiction",
    ) = InpBook(
        id = id,
        title = title,
        author = author,
        genre = genre,
    )

    private fun writeInpx(dir: Path, books: List<InpBook>) {
        writeInpxEntries(dir, listOf("books.inp" to books))
    }

    private fun writeInpxEntries(dir: Path, entries: List<Pair<String, List<InpBook>>>) {
        val inpxFile = dir.resolve("flibusta_fb2_local.inpx").toFile()
        ZipOutputStream(inpxFile.outputStream()).use { zip ->
            entries.forEach { [entryName, books] ->
                val lines = books.joinToString("\n", transform = ::rawBookLine)
                zip.putNextEntry(ZipEntry(entryName))
                zip.write(lines.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }

    private fun rawBookLine(b: InpBook): String = listOf(
        b.author,
        b.genre,
        b.title,
        "",
        "",
        b.id.toString(),
        "1024",
        b.id.toString(),
        if (b.deleted) "1" else "0",
        "fb2",
        "2024-01-01",
        "ru",
    ).joinToString("\u0004")

    private fun writeRawInpxEntries(dir: Path, entries: List<Pair<String, List<String>>>) {
        val inpxFile = dir.resolve("flibusta_fb2_local.inpx").toFile()
        ZipOutputStream(inpxFile.outputStream()).use { zip ->
            entries.forEach { [entryName, lines] ->
                zip.putNextEntry(ZipEntry(entryName))
                zip.write(lines.joinToString("\n").toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }

    private suspend fun countSynthetic(tx: TransactionProvider): Int =
        tx.transaction(READ_ONLY) {
            useTx { dsl ->
                dsl.selectCount()
                    .from(BOOKS)
                    .where(BOOKS.ID.ge(SYNTHETIC_ID_FLOOR))
                    .fetchOne(0, Int::class.java) ?: 0
            }
        }

    private suspend fun syntheticTitles(tx: TransactionProvider): List<String> =
        tx.transaction(READ_ONLY) {
            useTx { dsl ->
                dsl.select(BOOKS.TITLE)
                    .from(BOOKS)
                    .where(BOOKS.ID.ge(SYNTHETIC_ID_FLOOR))
                    .orderBy(BOOKS.ID)
                    .fetch(BOOKS.TITLE)
                    .filterNotNull()
            }
        }

    private suspend fun bookExists(tx: TransactionProvider, bookId: Int): Boolean =
        tx.transaction(READ_ONLY) {
            useTx { dsl ->
                (dsl.selectCount()
                    .from(BOOKS)
                    .where(BOOKS.ID.eq(bookId))
                    .fetchOne(0, Int::class.java) ?: 0) > 0
            }
        }

    private suspend fun archivePathForBook(tx: TransactionProvider, bookId: Int): String? =
        tx.transaction(READ_ONLY) {
            useTx { dsl ->
                dsl.select(BOOKS.ARCHIVE_PATH)
                    .from(BOOKS)
                    .where(BOOKS.ID.eq(bookId))
                    .fetchOne(BOOKS.ARCHIVE_PATH)
            }
        }

    private suspend fun authorsForBook(tx: TransactionProvider, bookId: Int): List<String> =
        tx.transaction(READ_ONLY) {
            useTx { dsl ->
                dsl.select(AUTHORS.FULL_NAME)
                    .from(AUTHORS)
                    .join(BOOK_AUTHORS).on(AUTHORS.ID.eq(BOOK_AUTHORS.AUTHOR_ID))
                    .where(BOOK_AUTHORS.BOOK_ID.eq(bookId))
                    .orderBy(AUTHORS.FULL_NAME)
                    .fetch(AUTHORS.FULL_NAME)
                    .filterNotNull()
            }
        }

    private suspend fun genresForBook(tx: TransactionProvider, bookId: Int): List<String> =
        tx.transaction(READ_ONLY) {
            useTx { dsl ->
                dsl.select(GENRES.NAME)
                    .from(GENRES)
                    .join(BOOK_GENRES).on(GENRES.ID.eq(BOOK_GENRES.GENRE_ID))
                    .where(BOOK_GENRES.BOOK_ID.eq(bookId))
                    .orderBy(GENRES.NAME)
                    .fetch(GENRES.NAME)
                    .filterNotNull()
            }
        }

    private suspend fun insertEnrichment(tx: TransactionProvider, bookId: Int, annotation: String) {
        tx.transaction(READ_WRITE) {
            val _ = useTx { dsl ->
                dsl.insertInto(BOOK_ENRICHMENT)
                    .set(BOOK_ENRICHMENT.BOOK_ID, bookId)
                    .set(BOOK_ENRICHMENT.ANNOTATION, annotation)
                    .set(BOOK_ENRICHMENT.STATUS, "DONE")
                    .execute()
            }
        }
    }

    private suspend fun enrichmentAnnotation(tx: TransactionProvider, bookId: Int): String? =
        tx.transaction(READ_ONLY) {
            useTx { dsl ->
                dsl.select(BOOK_ENRICHMENT.ANNOTATION)
                    .from(BOOK_ENRICHMENT)
                    .where(BOOK_ENRICHMENT.BOOK_ID.eq(bookId))
                    .fetchOne(BOOK_ENRICHMENT.ANNOTATION)
            }
        }

    private suspend fun stagingTableCount(tx: TransactionProvider): Int =
        tx.transaction(READ_ONLY) {
            useTx { dsl ->
                dsl.resultQuery("SELECT COUNT(*) AS c FROM sqlite_master WHERE type = 'table' AND name LIKE 'IMPORT_%'")
                    .fetchOne("c", Int::class.java) ?: 0
            }
        }

    private companion object {
        private const val SYNTHETIC_ID_FLOOR = 9000
    }
}
