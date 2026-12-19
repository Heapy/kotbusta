package io.heapy.kotbusta.ktor.routes.admin

import io.heapy.kotbusta.ktor.UserSession
import io.heapy.kotbusta.model.ImportJob
import io.heapy.kotbusta.model.ImportJob.JobStatus
import io.heapy.kotbusta.model.SearchQuery
import io.heapy.kotbusta.module
import io.heapy.kotbusta.test.DatabaseExtension
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.sessions.sessions
import io.ktor.server.sessions.set
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ImportRouteTest {
    @Test
    fun `admin can discard a staged import or approve it exactly once`() = testApplication {
        val admin = UserSession(1, "john.doe@example.com", "John Doe")
        val app = DatabaseExtension.createApplicationModule(
            mapOf(
                "KOTBUSTA_ADMIN_EMAIL" to admin.email,
                "KOTBUSTA_FEATURED_WORKER_INTERVAL_MS" to "0",
                "KOTBUSTA_EMBEDDING_MODEL_PATH" to "",
            ),
        )
        try {
            application {
                module(app)
                routing {
                    get("/test-login") {
                        call.sessions.set(admin)
                        call.respond(HttpStatusCode.NoContent)
                    }
                }
            }
            val browser = createClient { install(HttpCookies) }
            val archive = app.booksDataPath.value.resolve("flibusta_fb2_local.inpx")
            ZipOutputStream(Files.newOutputStream(archive)).use { zip ->
                zip.putNextEntry(ZipEntry("books.INP"))
                val row = listOf("Reed,Anna", "fiction", "Lantern", "", "", "912", "1024", "912", "0", "fb2")
                zip.write(row.joinToString("\u0004").toByteArray())
                zip.closeEntry()
            }

            suspend fun finishedJob(): ImportJob = withTimeout(10_000) {
                var job: ImportJob
                do {
                    val response = browser.get("/api/admin/jobs")
                    assertEquals(HttpStatusCode.OK, response.status)
                    val data = Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("data")
                    job = Json.decodeFromJsonElement<ImportJob>(data)
                    if (job.status == JobStatus.RUNNING) delay(10)
                } while (job.status == JobStatus.RUNNING)
                job
            }

            assertEquals(HttpStatusCode.NoContent, browser.get("/test-login").status)
            val route = "/api/admin/import"
            assertEquals(HttpStatusCode.OK, browser.post(route).status)
            val pending = finishedJob()
            assertEquals(JobStatus.AWAITING_CONFIRMATION, pending.status)
            val review = checkNotNull(pending.review)
            assertEquals(10, review.previousBooks)
            assertEquals(1, review.incomingBooks)
            assertEquals(HttpStatusCode.Conflict, browser.post(route).status)
            assertEquals(HttpStatusCode.OK, browser.post("$route/${review.id}/discard").status)
            assertEquals(JobStatus.CANCELLED, finishedJob().status)
            assertEquals(HttpStatusCode.OK, browser.post(route).status)
            val next = checkNotNull(finishedJob().review)
            assertEquals(HttpStatusCode.Conflict, browser.post("$route/${review.id}/confirm").status)
            assertEquals(HttpStatusCode.OK, browser.post("$route/${next.id}/confirm").status)
            assertEquals(HttpStatusCode.Conflict, browser.post("$route/${next.id}/confirm").status)
            assertEquals(JobStatus.COMPLETED, finishedJob().status)
            assertEquals(1L, app.bookSearchService.value.search(SearchQuery("Lantern")).total)
        } finally {
            app.close()
        }
    }
}
