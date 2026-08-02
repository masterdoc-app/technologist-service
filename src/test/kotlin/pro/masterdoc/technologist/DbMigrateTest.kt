package pro.masterdoc.technologist

import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import kotlin.test.Test
import kotlin.test.assertTrue

@Testcontainers(disabledWithoutDocker = true)
class DbMigrateTest {
    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("technologist")
            .withUsername("technologist")
            .withPassword("technologist")
    }

    @Test
    fun migratesCleanSchema() {
        Db.connect(postgres.jdbcUrl, postgres.username, postgres.password).use { dataSource ->
            dataSource.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery(
                        "SELECT tablename FROM pg_tables WHERE schemaname='public' ORDER BY 1",
                    ).use { resultSet ->
                        val names = buildList {
                            while (resultSet.next()) add(resultSet.getString(1))
                        }
                        assertTrue("technologist_jobs" in names)
                    }
                }
            }
        }
    }
}
