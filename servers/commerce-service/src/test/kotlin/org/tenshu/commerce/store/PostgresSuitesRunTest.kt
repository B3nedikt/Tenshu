package org.tenshu.commerce.store

import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ⚠⚠ The gate's own check that commerce's Postgres suites ran (`scripts/lib/commerce-postgres.sh`). Every one of them
 * returns at once and passes without `COMMERCE_TEST_DATABASE_URL`, so `scripts/run-gate.sh` starts a throwaway database
 * and also sets `TENSHU_GATE_REQUIRES_COMMERCE_DB`: if the URL then does not reach this JVM, or names no database that
 * answers, this goes red instead of the suites passing empty. A plain `./gradlew :commerce-service:test` sets neither and
 * passes here, as the suites do.
 */
class PostgresSuitesRunTest {
    @Test
    fun theGatesDatabaseReachesTheSuites() {
        if (System.getenv("TENSHU_GATE_REQUIRES_COMMERCE_DB") != "1") return
        val url = System.getenv("COMMERCE_TEST_DATABASE_URL")?.takeIf { it.isNotBlank() }
            ?: fail("the gate started a database for commerce's Postgres suites, but COMMERCE_TEST_DATABASE_URL did not reach the test JVM")
        DriverManager.getConnection(url).use { conn ->
            assertTrue(conn.createStatement().use { it.executeQuery("SELECT 1").next() }, "the database answers")
        }
    }
}
