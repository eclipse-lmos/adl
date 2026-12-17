// SPDX-FileCopyrightText: 2026 Deutsche Telekom AG and others
//
// SPDX-License-Identifier: Apache-2.0

package org.eclipse.lmos.adl.server

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import org.eclipse.lmos.adl.server.repositories.impl.db.PostgresOrganizationRepository
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.PostgreSQLContainer
import java.time.OffsetDateTime

/**
 * Verifies the production PostgreSQL migration for legacy organization API-key labels.
 */
@EnabledIf("isDockerAvailable", disabledReason = "Docker is not available")
class OrganizationApiKeyLabelMigrationTest {

    companion object {
        private const val MASTER_LABEL = "master"
        private const val INITIAL_LABEL = "initial"

        private const val ACTIVE_MASTER_API_KEY = "adl_org_live_active_master_key_org_one"
        private const val SECOND_ACTIVE_MASTER_API_KEY = "adl_org_live_active_master_key_org_two"
        private const val REVOKED_MASTER_API_KEY = "adl_org_live_revoked_master_key_org_one"
        private const val ACTIVE_CUSTOM_API_KEY = "adl_org_live_active_studio_key_org_one"

        @JvmStatic
        fun isDockerAvailable(): Boolean = try {
            DockerClientFactory.instance().isDockerAvailable
        } catch (_: Exception) {
            false
        }

        private val postgres = PostgreSQLContainer<Nothing>("postgres:17")
        private lateinit var dataSource: HikariDataSource

        @JvmStatic
        @BeforeAll
        fun setUp() {
            postgres.start()
            dataSource = HikariDataSource(HikariConfig().apply {
                jdbcUrl = postgres.jdbcUrl
                username = postgres.username
                password = postgres.password
                maximumPoolSize = 5
            })
        }

        @JvmStatic
        @AfterAll
        fun tearDown() {
            if (::dataSource.isInitialized) dataSource.close()
            if (postgres.isRunning) postgres.stop()
        }
    }

    @Test
    fun `migration changes only exact master labels and preserves api key authentication`() = runBlocking {
        Flyway.configure()
            .dataSource(dataSource)
            .target("3")
            .load()
            .migrate()
        seedOrganizationsAndApiKeys()

        val repository = PostgresOrganizationRepository(dataSource)
        assertApiKeyAuthentication(repository)

        val organizationsBefore = organizationSnapshot()
        val apiKeysBefore = apiKeySnapshot()
        val expectedApiKeys = apiKeysBefore.map { apiKey ->
            if (apiKey.label == MASTER_LABEL) apiKey.copy(label = INITIAL_LABEL) else apiKey
        }

        val flyway = Flyway.configure().dataSource(dataSource).load()
        val migrationResult = flyway.migrate()
        assertEquals(1, migrationResult.migrationsExecuted, "Expected only the new label migration to run")

        assertEquals(organizationsBefore, organizationSnapshot(), "Organization rows must remain unchanged")
        assertEquals(expectedApiKeys, apiKeySnapshot(), "Only exact master labels may change")
        assertApiKeyAuthentication(repository)

        val rerunResult = flyway.migrate()
        assertEquals(0, rerunResult.migrationsExecuted, "Re-running Flyway must not execute the migration again")
        assertEquals(organizationsBefore, organizationSnapshot(), "Flyway re-run must leave organizations unchanged")
        assertEquals(expectedApiKeys, apiKeySnapshot(), "Flyway re-run must leave API-key rows unchanged")
        assertApiKeyAuthentication(repository)
    }

    private fun seedOrganizationsAndApiKeys() {
        val organizations = listOf(
            OrganizationSeed("org-one", "Organization One", "First organization"),
            OrganizationSeed("org-two", "Organization Two", "Second organization"),
        )
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """INSERT INTO organizations (id, name, descriptions, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?)""".trimIndent(),
            ).use { statement ->
                organizations.forEachIndexed { index, organization ->
                    val createdAt = OffsetDateTime.parse("2025-01-0${index + 1}T00:00:00Z")
                    statement.setString(1, organization.id)
                    statement.setString(2, organization.name)
                    statement.setString(3, organization.descriptions)
                    statement.setObject(4, createdAt)
                    statement.setObject(5, createdAt.plusDays(1))
                    statement.addBatch()
                }
                statement.executeBatch()
            }

            connection.prepareStatement(
                """INSERT INTO organization_api_keys
                    (id, organization_id, label, hashed_key, masked_key, created_at, revoked)
                    VALUES (?, ?, ?, ?, ?, ?, ?)""".trimIndent(),
            ).use { statement ->
                apiKeySeeds().forEachIndexed { index, apiKey ->
                    statement.setString(1, apiKey.id)
                    statement.setString(2, apiKey.organizationId)
                    statement.setString(3, apiKey.label)
                    statement.setString(4, hashOrganizationApiKey(apiKey.rawApiKey))
                    statement.setString(5, "masked-${apiKey.id}")
                    val dayOfMonth = (index + 1).toString().padStart(2, '0')
                    statement.setObject(6, OffsetDateTime.parse("2025-02-${dayOfMonth}T00:00:00Z"))
                    statement.setBoolean(7, apiKey.revoked)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
        }
    }

    private suspend fun assertApiKeyAuthentication(repository: PostgresOrganizationRepository) {
        assertEquals("org-one", repository.resolveByApiKey(ACTIVE_MASTER_API_KEY)?.id)
        assertEquals("org-two", repository.resolveByApiKey(SECOND_ACTIVE_MASTER_API_KEY)?.id)
        assertEquals("org-one", repository.resolveByApiKey(ACTIVE_CUSTOM_API_KEY)?.id)
        assertNull(repository.resolveByApiKey(REVOKED_MASTER_API_KEY))
    }

    private fun organizationSnapshot(): List<OrganizationSnapshot> = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT id, name, descriptions, created_at, updated_at FROM organizations ORDER BY id",
            ).use { rows ->
                buildList {
                    while (rows.next()) {
                        add(
                            OrganizationSnapshot(
                                id = rows.getString("id"),
                                name = rows.getString("name"),
                                descriptions = rows.getString("descriptions"),
                                createdAt = rows.getObject("created_at", OffsetDateTime::class.java),
                                updatedAt = rows.getObject("updated_at", OffsetDateTime::class.java),
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun apiKeySnapshot(): List<ApiKeySnapshot> = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(
                """SELECT id, organization_id, label, hashed_key, masked_key, created_at, revoked
                    FROM organization_api_keys ORDER BY id""".trimIndent(),
            ).use { rows ->
                buildList {
                    while (rows.next()) {
                        add(
                            ApiKeySnapshot(
                                id = rows.getString("id"),
                                organizationId = rows.getString("organization_id"),
                                label = rows.getString("label"),
                                hashedKey = rows.getString("hashed_key"),
                                maskedKey = rows.getString("masked_key"),
                                createdAt = rows.getObject("created_at", OffsetDateTime::class.java),
                                revoked = rows.getBoolean("revoked"),
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun apiKeySeeds() = listOf(
        ApiKeySeed("master-active-one", "org-one", MASTER_LABEL, ACTIVE_MASTER_API_KEY, revoked = false),
        ApiKeySeed("master-revoked-one", "org-one", MASTER_LABEL, REVOKED_MASTER_API_KEY, revoked = true),
        ApiKeySeed("studio-active-one", "org-one", "studio", ACTIVE_CUSTOM_API_KEY, revoked = false),
        ApiKeySeed("master-active-two", "org-two", MASTER_LABEL, SECOND_ACTIVE_MASTER_API_KEY, revoked = false),
        ApiKeySeed("capitalized-master", "org-two", "Master", "capitalized-master-api-key", revoked = false),
        ApiKeySeed("uppercase-master", "org-two", "MASTER", "uppercase-master-api-key", revoked = false),
        ApiKeySeed("leading-space-master", "org-two", " master", "leading-space-api-key", revoked = false),
        ApiKeySeed("trailing-space-master", "org-two", "master ", "trailing-space-api-key", revoked = false),
        ApiKeySeed("master-prefix", "org-two", "master-key", "master-prefix-api-key", revoked = false),
        ApiKeySeed("initial-label", "org-two", INITIAL_LABEL, "already-initial-api-key", revoked = false),
    )

    /** Seed data for a single organization, inserted before the new migration runs. */
    private data class OrganizationSeed(
        val id: String,
        val name: String,
        val descriptions: String,
    )

    /** Seed data for an API key and its authentication credential. */
    private data class ApiKeySeed(
        val id: String,
        val organizationId: String,
        val label: String,
        val rawApiKey: String,
        val revoked: Boolean,
    )

    /** All persisted organization columns relevant to detecting unrelated changes. */
    private data class OrganizationSnapshot(
        val id: String,
        val name: String,
        val descriptions: String,
        val createdAt: OffsetDateTime,
        val updatedAt: OffsetDateTime,
    )

    /** All persisted API-key columns used to verify the migration changes labels only. */
    private data class ApiKeySnapshot(
        val id: String,
        val organizationId: String,
        val label: String,
        val hashedKey: String,
        val maskedKey: String,
        val createdAt: OffsetDateTime,
        val revoked: Boolean,
    )
}
