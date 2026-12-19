package io.heapy.kotbusta.ktor.routes

import io.heapy.kotbusta.ApplicationModule
import io.heapy.kotbusta.model.ApiResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
private data class HealthStatus(
    val status: String,
    val search: String,
    val searchAvailable: Boolean,
    val searchLastSuccessfulBuild: Instant?,
    val searchLastError: String?,
)

context(applicationModule: ApplicationModule)
fun Route.healthMetricsRoutes() {
    get("/health") {
        val search = applicationModule.bookSearchService.value.status()
        call.respond(
            ApiResponse.Success(
                data = HealthStatus(
                    status = "ok",
                    search = search.state.name,
                    searchAvailable = search.available,
                    searchLastSuccessfulBuild = search.lastSuccessfulBuild,
                    searchLastError = search.lastError,
                ),
            ),
        )
    }

    get("/metrics") {
        val token = applicationModule.metricsToken.value
        if (token != null) {
            val authorization = call.request.headers[HttpHeaders.Authorization]
            if (authorization != "Bearer $token") {
                call.respond(HttpStatusCode.Unauthorized, ApiResponse.Error("Unauthorized"))
                return@get
            }
        }

        call.respondText(
            text = applicationModule.prometheusRegistry.value.scrape(),
            contentType = ContentType.parse("text/plain; version=0.0.4; charset=utf-8"),
        )
    }
}
