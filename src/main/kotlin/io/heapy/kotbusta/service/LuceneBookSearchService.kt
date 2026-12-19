package io.heapy.kotbusta.service

import io.heapy.komok.tech.logging.Logger
import io.heapy.kotbusta.dao.getBookEmbedding
import io.heapy.kotbusta.dao.getBookSummariesByIds
import io.heapy.kotbusta.dao.getSearchIndexBooksPage
import io.heapy.kotbusta.dao.getSimilarBooks
import io.heapy.kotbusta.database.TransactionProvider
import io.heapy.kotbusta.database.TransactionType.READ_ONLY
import io.heapy.kotbusta.model.BookSummary
import io.heapy.kotbusta.model.SearchIndexBook
import io.heapy.kotbusta.model.SearchQuery
import io.heapy.kotbusta.model.SearchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.apache.lucene.analysis.Analyzer
import org.apache.lucene.analysis.standard.StandardAnalyzer
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute
import org.apache.lucene.document.Document
import org.apache.lucene.document.Field.Store.NO
import org.apache.lucene.document.Field.Store.YES
import org.apache.lucene.document.KnnFloatVectorField
import org.apache.lucene.document.StringField
import org.apache.lucene.document.TextField
import org.apache.lucene.index.DirectoryReader
import org.apache.lucene.index.IndexWriter
import org.apache.lucene.index.IndexWriterConfig
import org.apache.lucene.index.Term
import org.apache.lucene.index.VectorSimilarityFunction
import org.apache.lucene.search.BooleanClause
import org.apache.lucene.search.BooleanQuery
import org.apache.lucene.search.BoostQuery
import org.apache.lucene.search.FuzzyQuery
import org.apache.lucene.search.IndexSearcher
import org.apache.lucene.search.KnnFloatVectorQuery
import org.apache.lucene.search.MatchAllDocsQuery
import org.apache.lucene.search.PrefixQuery
import org.apache.lucene.search.Query
import org.apache.lucene.search.TermQuery
import org.apache.lucene.store.Directory
import org.apache.lucene.store.FSDirectory
import java.io.Closeable
import java.io.IOException
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.io.path.name
import kotlin.io.path.notExists
import kotlin.time.Clock
import kotlin.time.Instant

class LuceneBookSearchService(
    private val transactionProvider: TransactionProvider,
    indexPath: Path,
    private val embeddingService: EmbeddingService? = null,
    private val meterRegistry: MeterRegistry? = null,
    protectedPaths: List<Path> = emptyList(),
) : BookSearchService {
    private val indexPath = indexPath.also {
        require(it.toString().isNotBlank()) { "KOTBUSTA_LUCENE_INDEX_PATH must not be blank" }
    }.toAbsolutePath().normalize()
    private val store = LuceneIndexStore(this.indexPath, protectedPaths)
    private val analyzer: Analyzer = StandardAnalyzer()
    private val rebuildMutex = Mutex()
    private val rebuildRequested = AtomicBoolean(false)
    @Volatile
    private var indexStatus = SearchIndexStatus(SearchIndexState.BUILDING, available = false)
    private val activeIndexLock = java.util.concurrent.locks.ReentrantReadWriteLock()

    @Volatile
    private var activeIndex: ActiveIndex? = null

    @Volatile
    private var closed = false

    override fun initialize(scope: CoroutineScope) {
        try {
            if (activeIndex == null) {
                loadIndexIfCurrent(store.currentPath())?.let {
                    installActiveIndex(it)
                    log.info("Loaded Lucene search index from $indexPath")
                }
            }
        } catch (e: Exception) {
            recordFailure(e)
            return
        }
        scheduleRebuild(scope)
    }

    override fun scheduleRebuild(scope: CoroutineScope) {
        if (closed) {
            return
        }
        rebuildRequested.set(true)
        scope.launch {
            // The first waiter consumes all requests made before it starts.
            rebuildMutex.withLock {
                if (!closed && rebuildRequested.getAndSet(false)) {
                    rebuildIndexOnce(propagateFailure = false)
                }
            }
        }
    }

    override suspend fun rebuildNow() {
        if (closed) {
            return
        }
        // Build once from the committed catalog. Later enrichment requests
        // run separately so they cannot delay the post-import LiveLib refresh.
        rebuildMutex.withLock {
            if (!closed) {
                rebuildRequested.set(false)
                rebuildIndexOnce(propagateFailure = true)
            }
        }
    }

    override suspend fun search(query: SearchQuery): SearchResult {
        val semanticEnabled = query.query.isNotBlank() && embeddingService != null
        val searchMode = when {
            query.query.isBlank() -> "browse"
            semanticEnabled -> "hybrid"
            else -> "full_text"
        }
        val registry = meterRegistry
        val sample = registry?.let { Timer.start(it) }

        try {
            return searchMeasured(query, semanticEnabled)
        } finally {
            if (registry != null && sample != null) {
                sample.stop(registry.timer("kotbusta_search_duration", "mode", searchMode))
            }
        }
    }

    private suspend fun searchMeasured(
        query: SearchQuery,
        semanticEnabled: Boolean,
    ): SearchResult {
        // Cap both bounds so a huge ?limit/?offset can't force the collector to
        // gather an enormous number of hits (requestedHits = offset + limit).
        val sanitizedLimit = query.limit.coerceIn(0, MAX_SEARCH_LIMIT)
        val sanitizedOffset = query.offset.coerceIn(0, MAX_SEARCH_OFFSET)
        val normalizedQuery = query.copy(
            limit = sanitizedLimit,
            offset = sanitizedOffset,
        )

        if (semanticEnabled) {
            val embeddingService = embeddingService
                ?: error("Semantic search was selected without an embedding service")
            return semanticSearch(normalizedQuery, embeddingService)
        }

        val luceneQuery = buildLuceneQuery(normalizedQuery)
        val searchSnapshot = activeIndexLock.read {
            val searcher = activeIndex?.searcher
                ?: throw SearchIndexNotReadyException()

            val total = searcher.count(luceneQuery).toLong()
            if (total == 0L || sanitizedLimit == 0 || sanitizedOffset >= total) {
                return@read SearchSnapshot(
                    ids = emptyList(),
                    total = total,
                )
            }

            val requestedHits = sanitizedOffset + sanitizedLimit
            val topDocs = searcher.search(luceneQuery, requestedHits)
            val storedFields = searcher.storedFields()
            val ids = topDocs.scoreDocs
                .drop(sanitizedOffset)
                .take(sanitizedLimit)
                .map { scoreDoc ->
                    storedFields.document(scoreDoc.doc).get(FIELD_BOOK_ID).toInt()
                }

            SearchSnapshot(
                ids = ids,
                total = total,
            )
        }

        val books = if (searchSnapshot.ids.isEmpty()) {
            emptyList()
        } else {
            transactionProvider.transaction(READ_ONLY) {
                getBookSummariesByIds(
                    bookIds = searchSnapshot.ids,
                )
            }
        }

        return SearchResult(
            books = books,
            total = searchSnapshot.total,
            hasMore = sanitizedOffset + sanitizedLimit < searchSnapshot.total,
        )
    }

    override suspend fun findSimilar(bookId: Int, limit: Int): List<BookSummary> {
        val fallback = suspend {
            transactionProvider.transaction(READ_ONLY) {
                getSimilarBooks(bookId, limit)
            }
        }

        if (embeddingService == null) {
            return fallback()
        }

        val targetEmbedding = transactionProvider.transaction(READ_ONLY) {
            getBookEmbedding(bookId)
        } ?: return fallback()

        val ids = activeIndexLock.read {
            val searcher = activeIndex?.searcher ?: return@read null
            val topDocs = searcher.search(
                KnnFloatVectorQuery(FIELD_EMBEDDING, targetEmbedding, limit + 1),
                limit + 1,
            )
            val storedFields = searcher.storedFields()
            topDocs.scoreDocs
                .map { scoreDoc ->
                    storedFields.document(scoreDoc.doc).get(FIELD_BOOK_ID).toInt()
                }
                .filter { it != bookId }
                .take(limit)
        } ?: return fallback()

        return transactionProvider.transaction(READ_ONLY) {
            getBookSummariesByIds(ids)
        }
    }

    override fun close() {
        closed = true
        // Wait for any in-flight rebuild (which uses the analyzer via the index
        // writer) to finish before tearing down the shared analyzer and index, so
        // we never close the analyzer out from under a running rebuild.
        runBlocking {
            rebuildMutex.withLock {
                activeIndexLock.write {
                    activeIndex?.close()
                    activeIndex = null
                    indexStatus = indexStatus.copy(available = false)
                }
                analyzer.close()
            }
        }
    }

    override fun status(): SearchIndexStatus = indexStatus

    private fun recordFailure(error: Exception) {
        // Health is public. Keep paths and database diagnostics in the server log.
        indexStatus = indexStatus.copy(state = SearchIndexState.FAILED, lastError = error.javaClass.simpleName)
        log.error("Failed to prepare or rebuild Lucene search index", error)
    }

    private suspend fun rebuildIndexOnce(propagateFailure: Boolean) {
        indexStatus = indexStatus.copy(state = SearchIndexState.BUILDING, lastError = null)
        try {
            withContext(Dispatchers.IO) { buildAndPublishIndex() }
        } catch (e: CancellationException) {
            if (indexStatus.state == SearchIndexState.BUILDING) {
                indexStatus = indexStatus.copy(state = SearchIndexState.FAILED, lastError = "Cancelled")
            }
            throw e
        } catch (e: Exception) {
            recordFailure(e)
            if (propagateFailure) throw e
        }
    }

    private suspend fun buildAndPublishIndex() {
        val path = store.createGeneration()
        var opened: ActiveIndex? = null
        try {
            FSDirectory.open(path).use { buildIndex(it, path.name) }
            opened = loadIndexIfCurrent(path)
                ?: error("Lucene index build completed without a readable commit")
            store.publish(path)
        } catch (e: Throwable) {
            try {
                opened?.close()
                store.retire(path, opened?.files.orEmpty())
            } catch (cleanup: Exception) {
                e.addSuppressed(cleanup)
            }
            throw e
        }
        installActiveIndex(opened)
        log.info("Lucene search index rebuilt with ${opened.reader.numDocs()} books")
    }

    /**
     * Builds the index by streaming the catalog in keyset-paginated pages so the
     * whole book set is never held in memory at once.
     */
    private suspend fun buildIndex(directory: Directory, generation: String) {
        val config = IndexWriterConfig(analyzer).apply {
            openMode = IndexWriterConfig.OpenMode.CREATE
            commitOnClose = false
        }
        IndexWriter(directory, config).use { writer ->
            var afterId = 0
            while (true) {
                val page = transactionProvider.transaction(READ_ONLY) {
                    getSearchIndexBooksPage(afterId, INDEX_PAGE_SIZE)
                }
                if (page.isEmpty()) {
                    break
                }
                page.forEach { book ->
                    writer.addDocument(book.toDocument())
                }
                afterId = page.last().bookId
            }
            writer.setLiveCommitData(
                listOf(
                    java.util.AbstractMap.SimpleEntry(COMMIT_GENERATION_KEY, generation),
                    java.util.AbstractMap.SimpleEntry(COMMIT_SCHEMA_VERSION_KEY, SCHEMA_VERSION),
                    java.util.AbstractMap.SimpleEntry(COMMIT_BUILT_AT_KEY, Clock.System.now().toString()),
                ),
            )
            writer.commit()
        }
    }

    private fun buildLuceneQuery(query: SearchQuery): Query {
        val root = BooleanQuery.Builder()
        var hasClause = false

        buildTextQuery(query.query)?.let {
            root.add(it, BooleanClause.Occur.MUST)
            hasClause = true
        }

        buildAuthorFilter(query.author)?.let {
            root.add(it, BooleanClause.Occur.MUST)
            hasClause = true
        }

        query.genre
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let { genre ->
                root.add(
                    TermQuery(Term(FIELD_GENRE, normalizeKeyword(genre))),
                    BooleanClause.Occur.FILTER,
                )
                hasClause = true
            }

        query.language
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let { language ->
                root.add(
                    TermQuery(Term(FIELD_LANGUAGE, normalizeKeyword(language))),
                    BooleanClause.Occur.FILTER,
                )
                hasClause = true
            }

        return if (hasClause) {
            root.build()
        } else {
            MatchAllDocsQuery.INSTANCE
        }
    }

    private suspend fun semanticSearch(
        query: SearchQuery,
        embeddingService: EmbeddingService,
    ): SearchResult {
        val queryEmbedding = embeddingService.embedQuery(query.query)
        val filter = buildFilterQuery(query)
        val knnQuery = if (filter == null) {
            KnnFloatVectorQuery(FIELD_EMBEDDING, queryEmbedding, KNN_RESULT_LIMIT)
        } else {
            KnnFloatVectorQuery(FIELD_EMBEDDING, queryEmbedding, KNN_RESULT_LIMIT, filter)
        }
        val textQuery = buildLuceneQuery(query)

        val ids = activeIndexLock.read {
            val searcher = activeIndex?.searcher
                ?: throw SearchIndexNotReadyException()

            fuseHybridResults(
                vectorIds = collectBookIds(searcher, knnQuery, KNN_RESULT_LIMIT),
                textIds = collectBookIds(searcher, textQuery, KNN_RESULT_LIMIT),
            )
        }

        val books = if (ids.isEmpty()) {
            emptyList()
        } else {
            transactionProvider.transaction(READ_ONLY) {
                getBookSummariesByIds(ids)
            }
        }

        return SearchResult(
            books = books,
            total = books.size.toLong(),
            hasMore = false,
        )
    }

    private fun collectBookIds(
        searcher: IndexSearcher,
        query: Query,
        limit: Int,
    ): List<Int> {
        val storedFields = searcher.storedFields()
        return searcher.search(query, limit).scoreDocs.map { scoreDoc ->
            storedFields.document(scoreDoc.doc).get(FIELD_BOOK_ID).toInt()
        }
    }

    private fun fuseHybridResults(
        vectorIds: List<Int>,
        textIds: List<Int>,
    ): List<Int> {
        val scores = LinkedHashMap<Int, HybridScore>()

        fun add(ids: List<Int>, weight: Double) {
            ids.forEachIndexed { index, bookId ->
                val rank = index + 1
                val score = scores.getOrPut(bookId) { HybridScore() }
                score.value += weight / (RRF_RANK_CONSTANT + rank)
                score.bestRank = minOf(score.bestRank, rank)
            }
        }

        add(vectorIds, VECTOR_RRF_WEIGHT)
        add(textIds, TEXT_RRF_WEIGHT)

        return scores
            .asSequence()
            .sortedWith(
                compareByDescending<Map.Entry<Int, HybridScore>> { it.value.value }
                    .thenBy { it.value.bestRank }
                    .thenBy { it.key },
            )
            .take(KNN_RESULT_LIMIT)
            .map { it.key }
            .toList()
    }

    private fun buildFilterQuery(query: SearchQuery): Query? {
        val root = BooleanQuery.Builder()
        var hasClause = false

        buildAuthorFilter(query.author)?.let {
            root.add(it, BooleanClause.Occur.FILTER)
            hasClause = true
        }

        query.genre
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let { genre ->
                root.add(
                    TermQuery(Term(FIELD_GENRE, normalizeKeyword(genre))),
                    BooleanClause.Occur.FILTER,
                )
                hasClause = true
            }

        query.language
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let { language ->
                root.add(
                    TermQuery(Term(FIELD_LANGUAGE, normalizeKeyword(language))),
                    BooleanClause.Occur.FILTER,
                )
                hasClause = true
            }

        return if (hasClause) root.build() else null
    }

    private fun buildTextQuery(input: String): Query? {
        val tokens = analyzeTokens(FIELD_TITLE, input)
        if (tokens.isEmpty()) {
            return null
        }

        return BooleanQuery.Builder().apply {
            tokens.forEach { token ->
                add(buildTokenQuery(token), BooleanClause.Occur.MUST)
            }
        }.build()
    }

    private fun buildAuthorFilter(input: String?): Query? {
        val author = input?.trim().orEmpty()
        if (author.isEmpty()) {
            return null
        }

        val tokens = analyzeTokens(FIELD_AUTHORS, author)
        if (tokens.isEmpty()) {
            return null
        }

        return BooleanQuery.Builder().apply {
            tokens.forEach { token ->
                add(buildFieldTokenQuery(FIELD_AUTHORS, token, AUTHOR_EXACT_BOOST, AUTHOR_PREFIX_BOOST, includeFuzzy = false), BooleanClause.Occur.MUST)
            }
        }.build()
    }

    private fun buildTokenQuery(token: String): Query {
        return BooleanQuery.Builder().apply {
            add(buildFieldTokenQuery(FIELD_TITLE, token, TITLE_EXACT_BOOST, TITLE_PREFIX_BOOST, includeFuzzy = true), BooleanClause.Occur.SHOULD)
            add(buildFieldTokenQuery(FIELD_AUTHORS, token, AUTHORS_EXACT_BOOST, AUTHORS_PREFIX_BOOST, includeFuzzy = true), BooleanClause.Occur.SHOULD)
            add(buildFieldTokenQuery(FIELD_SERIES, token, SERIES_EXACT_BOOST, SERIES_PREFIX_BOOST, includeFuzzy = true), BooleanClause.Occur.SHOULD)
            add(buildFieldTokenQuery(FIELD_ANNOTATION, token, ANNOTATION_EXACT_BOOST, ANNOTATION_PREFIX_BOOST, includeFuzzy = true), BooleanClause.Occur.SHOULD)
            setMinimumNumberShouldMatch(1)
        }.build()
    }

    private fun buildFieldTokenQuery(
        field: String,
        token: String,
        exactBoost: Float,
        prefixBoost: Float,
        includeFuzzy: Boolean,
    ): Query {
        return BooleanQuery.Builder().apply {
            add(BoostQuery(TermQuery(Term(field, token)), exactBoost), BooleanClause.Occur.SHOULD)
            add(BoostQuery(PrefixQuery(Term(field, token)), prefixBoost), BooleanClause.Occur.SHOULD)

            if (includeFuzzy && token.length >= FUZZY_MIN_LENGTH) {
                add(
                    BoostQuery(
                        FuzzyQuery(Term(field, token), FUZZY_MAX_EDITS, FUZZY_PREFIX_LENGTH),
                        when (field) {
                            FIELD_TITLE -> TITLE_FUZZY_BOOST
                            FIELD_AUTHORS -> AUTHORS_FUZZY_BOOST
                            FIELD_ANNOTATION -> ANNOTATION_FUZZY_BOOST
                            else -> SERIES_FUZZY_BOOST
                        },
                    ),
                    BooleanClause.Occur.SHOULD,
                )
            }

            setMinimumNumberShouldMatch(1)
        }.build()
    }

    private fun analyzeTokens(
        field: String,
        input: String,
    ): List<String> {
        if (input.isBlank()) {
            return emptyList()
        }

        val tokens = mutableListOf<String>()
        analyzer.tokenStream(field, input).use { tokenStream ->
            val termAttribute = tokenStream.addAttribute(CharTermAttribute::class.java)
            tokenStream.reset()
            while (tokenStream.incrementToken()) {
                tokens += termAttribute.toString()
            }
            tokenStream.end()
        }
        return tokens
    }

    private fun loadIndexIfCurrent(path: Path): ActiveIndex? {
        if (path.notExists()) {
            return null
        }

        val directory = try {
            FSDirectory.open(path)
        } catch (_: IOException) {
            return null
        }

        try {
            if (!DirectoryReader.indexExists(directory)) {
                directory.close()
                return null
            }

            val reader = DirectoryReader.open(directory)
            val commit = reader.indexCommit
            if (commit.userData[COMMIT_SCHEMA_VERSION_KEY] != SCHEMA_VERSION ||
                (path != indexPath && commit.userData[COMMIT_GENERATION_KEY] != path.name)
            ) {
                reader.close()
                directory.close()
                return null
            }

            return ActiveIndex(
                path = path,
                files = commit.fileNames,
                builtAt = commit.userData[COMMIT_BUILT_AT_KEY]?.let(Instant::parseOrNull),
                directory = directory,
                reader = reader,
                searcher = IndexSearcher(reader),
            )
        } catch (e: Exception) {
            log.warn("Ignoring unreadable Lucene index at $path: ${e.message}")
            directory.close()
            return null
        }
    }

    private fun installActiveIndex(index: ActiveIndex) {
        val previous = activeIndexLock.write {
            val old = activeIndex
            activeIndex = index
            indexStatus = SearchIndexStatus(SearchIndexState.READY, available = true, lastSuccessfulBuild = index.builtAt)
            old
        }
        if (previous != null) {
            try {
                previous.close()
                store.retire(previous.path, previous.files)
            } catch (e: Exception) {
                log.warn("Failed to retire previous Lucene index at ${previous.path}", e)
            }
        }
    }

    private fun SearchIndexBook.toDocument(): Document {
        return Document().apply {
            add(StringField(FIELD_BOOK_ID, bookId.toString(), YES))
            add(TextField(FIELD_TITLE, title, NO))

            authors.forEach { author ->
                add(TextField(FIELD_AUTHORS, author, NO))
            }

            series?.takeIf(String::isNotBlank)?.let { seriesName ->
                add(TextField(FIELD_SERIES, seriesName, NO))
            }
            annotation?.takeIf(String::isNotBlank)?.let { annotation ->
                add(TextField(FIELD_ANNOTATION, annotation, NO))
            }
            embedding?.let { vector ->
                add(KnnFloatVectorField(FIELD_EMBEDDING, vector, VectorSimilarityFunction.DOT_PRODUCT))
            }

            add(StringField(FIELD_LANGUAGE, normalizeKeyword(language), NO))
            genres.forEach { genre ->
                add(StringField(FIELD_GENRE, normalizeKeyword(genre), NO))
            }
        }
    }

    private fun normalizeKeyword(value: String): String = value.trim().lowercase(Locale.ROOT)

    private data class SearchSnapshot(
        val ids: List<Int>,
        val total: Long,
    )

    private data class HybridScore(
        var value: Double = 0.0,
        var bestRank: Int = Int.MAX_VALUE,
    )

    private data class ActiveIndex(
        val path: Path,
        val files: Collection<String>,
        val builtAt: Instant?,
        val directory: Directory,
        val reader: DirectoryReader,
        val searcher: IndexSearcher,
    ) : Closeable {
        override fun close() {
            reader.close()
            directory.close()
        }
    }

    private companion object : Logger() {
        private const val SCHEMA_VERSION = "2"
        private const val COMMIT_GENERATION_KEY = "kotbusta_generation"
        private const val COMMIT_SCHEMA_VERSION_KEY = "schema_version"
        private const val COMMIT_BUILT_AT_KEY = "built_at"

        private const val FIELD_BOOK_ID = "bookId"
        private const val FIELD_TITLE = "title"
        private const val FIELD_AUTHORS = "authors"
        private const val FIELD_SERIES = "series"
        private const val FIELD_ANNOTATION = "annotation"
        private const val FIELD_EMBEDDING = "embedding"
        private const val FIELD_LANGUAGE = "language"
        private const val FIELD_GENRE = "genre"

        private const val INDEX_PAGE_SIZE = 5000
        private const val KNN_RESULT_LIMIT = 1000
        private const val RRF_RANK_CONSTANT = 60
        private const val VECTOR_RRF_WEIGHT = 1.0
        private const val TEXT_RRF_WEIGHT = 1.25

        private const val MAX_SEARCH_LIMIT = 100
        private const val MAX_SEARCH_OFFSET = 100_000

        private const val FUZZY_MIN_LENGTH = 5
        private const val FUZZY_MAX_EDITS = 1
        private const val FUZZY_PREFIX_LENGTH = 2

        private const val TITLE_EXACT_BOOST = 8f
        private const val TITLE_PREFIX_BOOST = 4f
        private const val TITLE_FUZZY_BOOST = 2f
        private const val AUTHORS_EXACT_BOOST = 5f
        private const val AUTHORS_PREFIX_BOOST = 3f
        private const val AUTHORS_FUZZY_BOOST = 1.5f
        private const val SERIES_EXACT_BOOST = 3f
        private const val SERIES_PREFIX_BOOST = 2f
        private const val SERIES_FUZZY_BOOST = 1f
        private const val ANNOTATION_EXACT_BOOST = 2f
        private const val ANNOTATION_PREFIX_BOOST = 1f
        private const val ANNOTATION_FUZZY_BOOST = 0.5f
        private const val AUTHOR_EXACT_BOOST = 3f
        private const val AUTHOR_PREFIX_BOOST = 1.5f
    }
}
