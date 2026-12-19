package io.heapy.kotbusta.service

import io.heapy.kotbusta.ApplicationModule
import io.heapy.kotbusta.database.TransactionContext
import io.heapy.kotbusta.database.TransactionProvider
import io.heapy.kotbusta.database.TransactionType
import io.heapy.kotbusta.database.TransactionType.READ_ONLY
import io.heapy.kotbusta.database.TransactionType.READ_WRITE
import io.heapy.kotbusta.database.useTx
import io.heapy.kotbusta.jooq.tables.references.BOOK_ENRICHMENT
import io.heapy.kotbusta.jooq.tables.references.BOOKS
import io.heapy.kotbusta.model.SearchQuery
import io.heapy.kotbusta.test.DatabaseExtension
import io.heapy.kotbusta.test.FakeEmbeddingService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@ExtendWith(DatabaseExtension::class)
class LuceneBookSearchServiceTest {
    @Test
    fun `single relative index directory supports rebuild and search`(app: ApplicationModule) = runBlocking {
        val relative = Files.createTempDirectory(Path.of("."), "kotbusta-index-test-").fileName
        val service = LuceneBookSearchService(app.transactionProvider.value, relative)
        try {
            service.rebuildNow()
            assertTrue(service.status().available)
            assertEquals(SearchIndexState.READY, service.state())
            assertEquals(10L, service.search(SearchQuery("")).total)
        } finally {
            service.close()
            val _ = relative.toFile().deleteRecursively()
        }
    }

    @Test
    fun `failed directory preparation is reported and a later scheduled rebuild recovers`(
        app: ApplicationModule,
        @TempDir dir: Path,
    ) = runBlocking {
        val blockingFile = Files.writeString(dir.resolve("blocked"), "preserve")
        val service = LuceneBookSearchService(app.transactionProvider.value, blockingFile.resolve("lucene"))
        try {
            coroutineScope { service.initialize(this) }
            val failure = service.status()
            assertEquals(SearchIndexState.FAILED, failure.state)
            assertFalse(failure.available)
            assertNotNull(failure.lastError)
            assertNull(failure.lastSuccessfulBuild)
            assertEquals("preserve", Files.readString(blockingFile))
            Files.delete(blockingFile)
            coroutineScope { service.scheduleRebuild(this) }
            val recovered = service.status()
            assertEquals(SearchIndexState.READY, recovered.state)
            assertTrue(recovered.available)
            assertNull(recovered.lastError)
            assertNotNull(recovered.lastSuccessfulBuild)
        } finally {
            service.close()
        }
    }

    @Test
    fun `post-import rebuild returns before queued enrichment rebuilds finish`(
        applicationModule: ApplicationModule,
    ) = runBlocking {
        val tx = applicationModule.transactionProvider.value
        // An empty catalog takes exactly one page read per rebuild.
        tx.transaction(READ_WRITE) {
            val _ = useTx { it.deleteFrom(BOOKS).execute() }
        }
        val started = Channel<Unit>()
        val proceed = Channel<Unit>()
        val gatedReads = object : TransactionProvider {
            override suspend fun <T> transaction(
                type: TransactionType,
                block: suspend context(TransactionContext) () -> T,
            ): T {
                started.send(Unit)
                proceed.receive()
                return tx.transaction(type, block)
            }
        }
        val index = LuceneBookSearchService(gatedReads, applicationModule.luceneIndexPath.value)

        try {
            withTimeout(5_000) {
                val imported = async { index.rebuildNow() }
                started.receive()
                assertEquals(SearchIndexState.BUILDING, index.state())
                assertFalse(index.status().available)
                repeat(3) { index.scheduleRebuild(this) }
                proceed.send(Unit)

                // One follow-up rebuild, independent of the import's completion.
                started.receive()
                imported.await()
                assertEquals(SearchIndexState.BUILDING, index.state())
                assertTrue(index.status().available)
                proceed.send(Unit)
            }
            assertEquals(SearchIndexState.READY, index.state())
        } finally {
            index.close()
        }
    }

    @Test
    fun `rebuild handles catalogs larger than one SQLite lookup batch`(
        applicationModule: ApplicationModule,
    ) = runBlocking {
        addBulkSearchFixtures(applicationModule, bookCount = 600)

        val searchService = applicationModule.bookSearchService.value
        searchService.rebuildNow()

        // Page through results (server caps per-page size) and verify the rebuild
        // indexed the whole catalog across SQLite lookup-batch boundaries.
        val pageSize = 100
        val titles = mutableListOf<String>()
        var offset = 0
        var total = 0L
        while (true) {
            val page = searchService.search(
                query = SearchQuery(query = "bulk", limit = pageSize, offset = offset),
            )
            total = page.total
            if (page.books.isEmpty()) break
            titles += page.books.map { it.title }
            offset += pageSize
            if (offset >= total) break
        }

        assertEquals(600L, total)
        assertEquals(600, titles.size)
        assertTrue(titles.all { it.startsWith("Bulk Search Book") })
    }

    @Test
    fun `rebuild retires its previous generation and preserves unrelated files and backups`(
        applicationModule: ApplicationModule,
        @TempDir dir: Path,
    ) = runBlocking {
        addBulkSearchFixtures(applicationModule, bookCount = 5)

        val indexPath = Files.createDirectory(dir.resolve("lucene"))
        val pointer = indexPath.resolve("kotbusta.current")
        val unrelated = Files.writeString(indexPath.resolve("saved.txt"), "preserve")
        val backup = Files.createDirectory(dir.resolve("lucene-backup"))
        val saved = Files.writeString(backup.resolve("saved.txt"), "backup")
        val service = LuceneBookSearchService(
            transactionProvider = applicationModule.transactionProvider.value,
            indexPath = indexPath,
        )
        try {
            service.rebuildNow()
            assertTrue(service.search(SearchQuery(query = "bulk", limit = 10)).total > 0)
            val first = indexPath.resolve(Files.readString(pointer))
            assertTrue(Files.isDirectory(first))
            service.rebuildNow()
            assertFalse(Files.exists(first))
            val second = indexPath.resolve(Files.readString(pointer))
            val unowned = Files.writeString(second.resolve("user.txt"), "mine")
            service.rebuildNow()
            assertEquals("mine", Files.readString(unowned))
            assertEquals("backup", Files.readString(saved))
            assertEquals("preserve", Files.readString(unrelated))
            assertEquals(5L, service.search(SearchQuery(query = "bulk", limit = 10)).total)
        } finally {
            service.close()
        }
    }

    @Test
    fun `index cannot overlap SQLite books or uploads even through an alias`(@TempDir dir: Path) {
        val shared = Files.createDirectory(dir.resolve("shared"))
        val alias = Files.createSymbolicLink(dir.resolve("alias"), shared)
        val database = shared.resolve("kotbusta.db")
        val app = DatabaseExtension.createApplicationModule(
            mapOf(
                "KOTBUSTA_DB_PATH" to database.toString(),
                "KOTBUSTA_LUCENE_INDEX_PATH" to alias.toString(),
                "KOTBUSTA_KINDLE_UPLOAD_PATH" to dir.resolve("uploads").toString(),
            ),
        )
        try {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { app.bookSearchService.value.rebuildNow() }
            }
            assertTrue(Files.isRegularFile(database))
            val total = runBlocking {
                app.transactionProvider.value.transaction(READ_ONLY) { useTx { it.fetchCount(BOOKS) } }
            }
            assertEquals(10, total)
            for (root in listOf(dir, app.booksDataPath.value, app.kindleUploadPath.value.resolve("index"))) {
                val index = LuceneBookSearchService(
                    app.transactionProvider.value,
                    root,
                    protectedPaths = listOf(app.booksDataPath.value, app.kindleUploadPath.value),
                )
                try {
                    assertThrows(IllegalArgumentException::class.java) { runBlocking { index.rebuildNow() } }
                } finally {
                    index.close()
                }
            }
        } finally {
            app.close()
        }
    }

    @Test
    fun `a failed rebuild keeps serving and restart loads only the last committed generation`(
        app: ApplicationModule,
        @TempDir dir: Path,
    ) = runBlocking {
        var fail = false
        val source = object : TransactionProvider {
            override suspend fun <T> transaction(
                type: TransactionType,
                block: suspend context(TransactionContext) () -> T,
            ): T {
                check(!fail) { "Interrupted catalog read" }
                return app.transactionProvider.value.transaction(type, block)
            }
        }
        val service = LuceneBookSearchService(source, dir)
        try {
            service.rebuildNow()
            val pointer = dir.resolve("kotbusta.current")
            val committed = Files.readString(pointer)
            val builtAt = service.status().lastSuccessfulBuild
            assertNotNull(builtAt)
            fail = true
            assertThrows(IllegalStateException::class.java) { runBlocking { service.rebuildNow() } }
            fail = false
            assertEquals(SearchIndexState.FAILED, service.state())
            assertTrue(service.status().available)
            assertEquals(builtAt, service.status().lastSuccessfulBuild)
            assertEquals("IllegalStateException", service.status().lastError)
            assertEquals(committed, Files.readString(pointer))
            assertEquals(10L, service.search(SearchQuery("")).total)
            assertEquals(setOf(committed, "kotbusta.current"), Files.list(dir).use { paths ->
                paths.map { it.fileName.toString() }.toList().toSet()
            })
        } finally {
            service.close()
        }
        val orphan = Files.createDirectory(dir.resolve("index-11111111-1111-1111-1111-111111111111"))
        val restarted = LuceneBookSearchService(source, dir)
        try {
            // Disable the scheduled rebuild so only a successful disk load can serve the query.
            restarted.initialize(CoroutineScope(Job().apply { cancel() }))
            assertNotNull(restarted.status().lastSuccessfulBuild)
            assertEquals(10L, restarted.search(SearchQuery("")).total)
            assertTrue(Files.isDirectory(orphan))
        } finally {
            restarted.close()
        }
    }

    @Test
    fun `a foreign pointer cannot redirect cleanup or be overwritten`(
        app: ApplicationModule,
        @TempDir dir: Path,
    ) {
        val saved = Files.writeString(dir.resolve("original"), "preserve")
        val pointer = Files.createSymbolicLink(dir.resolve("kotbusta.current"), saved)
        val index = LuceneBookSearchService(app.transactionProvider.value, dir)
        try {
            assertThrows(IllegalStateException::class.java) { runBlocking { index.rebuildNow() } }
            assertTrue(Files.isSymbolicLink(pointer))
            assertEquals("preserve", Files.readString(saved))
        } finally {
            index.close()
        }
    }

    @Test
    fun `semantic search ranks books by stored embeddings`(
        applicationModule: ApplicationModule,
    ) = runBlocking {
        seedEmbeddingFixtures(applicationModule)
        val searchService = semanticSearchService(applicationModule)

        try {
            searchService.rebuildNow()

            val result = searchService.search(SearchQuery(query = "wizard school", limit = 10))

            assertEquals(false, result.hasMore)
            assertTrue(result.total >= 3)
            assertEquals(1, result.books.first().id)
            assertEquals(listOf("wizard school"), searchService.fakeEmbeddingService.queryInputs)
        } finally {
            searchService.close()
        }
    }

    @Test
    fun `semantic search includes lexical matches without embeddings`(
        applicationModule: ApplicationModule,
    ) = runBlocking {
        seedEmbeddingFixtures(applicationModule)
        val searchService = semanticSearchService(applicationModule)

        try {
            searchService.rebuildNow()

            val result = searchService.search(SearchQuery(query = "mistborn", limit = 10))

            assertEquals(false, result.hasMore)
            assertEquals(10, result.books.first().id)
            assertTrue(result.books.any { it.id == 10 })
        } finally {
            searchService.close()
        }
    }

    @Test
    fun `findSimilar uses nearest vector when target embedding exists`(
        applicationModule: ApplicationModule,
    ) = runBlocking {
        seedEmbeddingFixtures(applicationModule)
        val searchService = semanticSearchService(applicationModule)

        try {
            searchService.rebuildNow()

            val similar = searchService.findSimilar(bookId = 1, limit = 1)

            assertEquals(listOf(2), similar.map { it.id })
        } finally {
            searchService.close()
        }
    }

    private suspend fun addBulkSearchFixtures(
        applicationModule: ApplicationModule,
        bookCount: Int,
    ) {
        applicationModule.transactionProvider.value.transaction(READ_WRITE) {
            useTx { dslContext ->
                repeat(bookCount) { index ->
                    val bookId = BULK_BOOK_START_ID + index
                    dslContext.execute(
                        """
                        INSERT INTO BOOKS (
                            ID,
                            TITLE,
                            LANGUAGE,
                            SERIES_ID,
                            SERIES_NUMBER,
                            FILE_FORMAT,
                            FILE_PATH,
                            ARCHIVE_PATH,
                            FILE_SIZE,
                            DATE_ADDED,
                            COVER_IMAGE,
                            CREATED_AT
                        ) VALUES (?, ?, ?, NULL, NULL, ?, ?, ?, ?, ?, NULL, ?)
                        """.trimIndent(),
                        bookId,
                        "Bulk Search Book $bookId",
                        "en",
                        "fb2",
                        "/books/$bookId.fb2",
                        "/archive/$bookId.zip",
                        1024,
                        BULK_BOOK_TIMESTAMP,
                        BULK_BOOK_TIMESTAMP,
                    )
                    dslContext.execute(
                        "INSERT INTO BOOK_AUTHORS (BOOK_ID, AUTHOR_ID) VALUES (?, ?)",
                        bookId,
                        BULK_AUTHOR_ID,
                    )
                    dslContext.execute(
                        "INSERT INTO BOOK_GENRES (BOOK_ID, GENRE_ID) VALUES (?, ?)",
                        bookId,
                        BULK_GENRE_ID,
                    )
                }
            }
        }
    }

    private suspend fun seedEmbeddingFixtures(applicationModule: ApplicationModule) {
        applicationModule.transactionProvider.value.transaction(READ_WRITE) {
            useTx { dslContext ->
                listOf(
                    1 to FakeEmbeddingService.vectorFor("harry magic"),
                    2 to FakeEmbeddingService.vectorFor("harry wizard"),
                    5 to FakeEmbeddingService.vectorFor("overlook horror"),
                    8 to FakeEmbeddingService.vectorFor("foundation galaxy"),
                ).forEach { [bookId, embedding] ->
                    dslContext.update(BOOK_ENRICHMENT)
                        .set(BOOK_ENRICHMENT.EMBEDDING, EmbeddingCodec.encode(embedding))
                        .where(BOOK_ENRICHMENT.BOOK_ID.eq(bookId))
                        .execute()
                }
            }
        }
    }

    private fun semanticSearchService(applicationModule: ApplicationModule): SemanticSearchServiceFixture {
        val embeddingService = FakeEmbeddingService()
        return SemanticSearchServiceFixture(
            fakeEmbeddingService = embeddingService,
            service = LuceneBookSearchService(
                transactionProvider = applicationModule.transactionProvider.value,
                indexPath = Files.createTempDirectory("test-kotbusta-semantic-lucene-"),
                embeddingService = embeddingService,
            ),
        )
    }

    private class SemanticSearchServiceFixture(
        val fakeEmbeddingService: FakeEmbeddingService,
        private val service: LuceneBookSearchService,
    ) {
        suspend fun rebuildNow() = service.rebuildNow()

        suspend fun search(query: SearchQuery) = service.search(query)

        suspend fun findSimilar(bookId: Int, limit: Int) = service.findSimilar(bookId, limit)

        fun close() = service.close()
    }

    private companion object {
        private const val BULK_BOOK_START_ID = 1000
        private const val BULK_AUTHOR_ID = 7
        private const val BULK_GENRE_ID = 5
        private const val BULK_BOOK_TIMESTAMP = "2024-02-01T00:00:00Z"
    }
}
