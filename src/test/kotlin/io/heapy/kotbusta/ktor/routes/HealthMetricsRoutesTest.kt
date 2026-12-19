package io.heapy.kotbusta.ktor.routes

import io.heapy.kotbusta.ApplicationModule
import io.heapy.kotbusta.module
import io.heapy.kotbusta.test.DatabaseExtension
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class HealthMetricsRoutesTest {
    @Test
    fun `blank session keys from Compose allow startup and issue temporary keys`() = testApplication {
        val app = DatabaseExtension.createApplicationModule(
            mapOf(
                "KOTBUSTA_SESSION_SIGN_KEY" to "",
                "KOTBUSTA_SESSION_ENCRYPT_KEY" to " ",
                "KOTBUSTA_FEATURED_WORKER_INTERVAL_MS" to "0",
            ),
        )
        try {
            application { module(app) }
            assertEquals(HttpStatusCode.OK, client.get("/health").status)
            assertEquals(32, app.sessionConfig.value.secretSignKey.hexToByteArray().size)
            assertEquals(16, app.sessionConfig.value.secretEncryptKey.hexToByteArray().size)
        } finally {
            app.close()
        }
    }

    @Test
    fun `configured session keys survive parsing and invalid settings identify only the variable`() {
        val sign = "KOTBUSTA_SESSION_SIGN_KEY"
        val encrypt = "KOTBUSTA_SESSION_ENCRYPT_KEY"
        val keys = mapOf(sign to "ab".repeat(32), encrypt to "CD".repeat(16))
        val app = ApplicationModule()
        app.envOverrides.setValue(keys)
        assertEquals(keys[sign], app.sessionConfig.value.secretSignKey)
        assertEquals(keys[encrypt], app.sessionConfig.value.secretEncryptKey)

        for ([variable, value] in listOf(sign to "not-hex!", sign to "abc", encrypt to "abcdef")) {
            val invalid = ApplicationModule()
            invalid.envOverrides.setValue(keys + (variable to value))
            val error = assertThrows(IllegalArgumentException::class.java) { val _ = invalid.sessionConfig.value }
            assertTrue(error.message.orEmpty().contains(variable))
            assertFalse(error.message.orEmpty().contains(value))
        }
    }

    @Test
    fun `health distinguishes unavailable search without exposing private paths`(@TempDir dir: Path) = testApplication {
        val indexPath = Files.createDirectory(dir.resolve("private-index"))
        Files.writeString(indexPath.resolve("kotbusta.current"), "not a generation")
        val app = DatabaseExtension.createApplicationModule(
            mapOf(
                "KOTBUSTA_LUCENE_INDEX_PATH" to indexPath.toString(),
                "KOTBUSTA_FEATURED_WORKER_INTERVAL_MS" to "0",
            ),
        )
        try {
            application { module(app) }
            val response = client.get("/health")
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status)
            val data = Json.parseToJsonElement(body).jsonObject.getValue("data").jsonObject
            assertEquals("FAILED", data.getValue("search").jsonPrimitive.content)
            assertFalse(data.getValue("searchAvailable").jsonPrimitive.boolean)
            assertEquals("IllegalStateException", data.getValue("searchLastError").jsonPrimitive.content)
            assertFalse(body.contains("private-index"))
        } finally {
            app.close()
        }
    }

    @Test
    fun `health is available without authentication`() = testApplication {
        val applicationModule = DatabaseExtension.createApplicationModule()
        try {
            application { module(applicationModule) }

            val response = client.get("/health")
            val body = response.bodyAsText()

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(body.contains("ok"), body)
            assertTrue(body.contains("search"), body)
        } finally {
            applicationModule.close()
        }
    }

    @Test
    fun `metrics can be protected by bearer token`() = testApplication {
        val applicationModule = DatabaseExtension.createApplicationModule(
            extraEnv = mapOf("KOTBUSTA_METRICS_TOKEN" to "secret-token"),
        )
        try {
            application { module(applicationModule) }

            val unauthorized = client.get("/metrics")
            assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)

            val authorized = client.get("/metrics") {
                header(HttpHeaders.Authorization, "Bearer secret-token")
            }

            assertEquals(HttpStatusCode.OK, authorized.status)
            assertTrue(authorized.bodyAsText().contains("jvm_"))
        } finally {
            applicationModule.close()
        }
    }
}
