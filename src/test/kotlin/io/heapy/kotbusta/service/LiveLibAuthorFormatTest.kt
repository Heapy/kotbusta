package io.heapy.kotbusta.service

import io.heapy.kotbusta.dao.LIVELIB_TOP_SOURCE
import io.heapy.kotbusta.dao.getFeaturedBooks
import io.heapy.kotbusta.database.TransactionType.READ_ONLY
import io.heapy.kotbusta.model.ImportStats
import io.heapy.kotbusta.model.SearchQuery
import io.heapy.kotbusta.test.DatabaseExtension
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LiveLibAuthorFormatTest {
    @Test
    fun `an INPX patronymic can be absent on LiveLib`() = verify("Толстой,Лев,Николаевич:", expectedCount = 5)

    @Test
    fun `two-part names match in either order`() = verify("Толстой,Лев,:", expectedCount = 5)

    @Test
    fun `same first name alone cannot assign ratings to another author`() = verify("Толстов,Лев,:", expectedCount = 0)

    @Test
    fun `a different given name cannot match by prefix`() = verify("Толстой,Левон,:", expectedCount = 0)

    @Test
    fun `a matching coauthor can appear second in the INPX`() =
        verify("Другой,Автор,:Толстой,Лев,Николаевич:", expectedCount = 5)

    @Test
    fun `a one-word pen name can match`() = verify("Гомер,,:", expectedCount = 5, liveLibAuthor = "Гомер")

    private fun verify(
        author: String,
        expectedCount: Int,
        liveLibAuthor: String = "Лев Толстой",
    ) = testApplication {
        val ids = (9001..9005).toList()
        val page = ids.joinToString("\n") { id ->
            """
            <li class="book-item__item">
                <span class="book-item__title">Дорога к маяку $id</span>
                <span class="book-item__author">$liveLibAuthor</span>
                <span class="book-item__rating">4.5</span>
            </li>
            """.trimIndent()
        }
        externalServices {
            hosts("https://www.livelib.ru") {
                routing { get("/books/top") { call.respondText(page) } }
            }
        }
        val app = DatabaseExtension.createApplicationModule(
            mapOf(
                "KOTBUSTA_EMBEDDING_MODEL_PATH" to "",
                "KOTBUSTA_IMPORT_MAX_DROP_PERCENT" to "50",
                "KOTBUSTA_FEATURED_WORKER_INTERVAL_MS" to "0",
                "KOTBUSTA_FEATURED_WORKER_PAGE_COUNT" to "1",
            ),
        )
        try {
            app.httpClient.setValue(client)
            val data = ids.joinToString("\n") { id ->
                listOf(
                    author, "fiction", "Дорога к маяку $id", "", "", "$id", "1024", "$id",
                    "0", "fb2", "2024-01-01", "ru",
                ).joinToString("\u0004")
            }
            val dir = app.booksDataPath.value
            ZipOutputStream(Files.newOutputStream(dir.resolve("flibusta_fb2_local.inpx"))).use { zip ->
                zip.putNextEntry(ZipEntry("books.inp"))
                zip.write(data.toByteArray())
                zip.closeEntry()
            }
            app.inpxParser.value.parseAndImport(dir, ImportStats())
            val search = app.bookSearchService.value
            search.rebuildNow()
            val retrievable = ids.count { id ->
                search.search(SearchQuery("Дорога к маяку $id $liveLibAuthor", limit = 5)).books.any { it.id == id }
            }
            assertEquals(ids.size, retrievable, "Lucene must return the candidates before author verification")

            app.featuredBooksWorker.value.runOnce()
            val featured = app.transactionProvider.value.transaction(READ_ONLY) {
                getFeaturedBooks(LIVELIB_TOP_SOURCE, 40)
            }
            assertEquals(expectedCount, featured.size)
        } finally {
            app.close()
        }
    }
}
