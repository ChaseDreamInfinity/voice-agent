package io.github.chasedreaminfinity.voiceagent.memory

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * One-shot legacy-JSON → Room migration. Verifies that the first
 * `MemoryStore` construction against a directory containing the previous
 * build's `facts.json` / `episodes.json` ingests their contents and
 * renames the files so they don't run again on the next launch.
 */
class MigrationFromJsonTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun seed(rootDir: File, facts: List<SemanticFact>, episodes: List<Episode>) {
        rootDir.mkdirs()
        val store = JsonStore(rootDir)
        if (facts.isNotEmpty()) store.saveList("facts", facts)
        if (episodes.isNotEmpty()) store.saveList("episodes", episodes)
    }

    @Test fun `facts and episodes are ingested into the DAOs`() = runTest {
        val now = 1_700_000_000_000L
        seed(
            tmp.root,
            facts = listOf(
                SemanticFact("name", "Alice", FactCategory.DEMOGRAPHICS, 1.0, null, now, now),
                SemanticFact("employer", "Globex", FactCategory.DEMOGRAPHICS, 1.0, null, now, now),
            ),
            episodes = listOf(
                Episode("s1", now, now + 1000, "summary one", emptyList(), emptyList()),
            ),
        )

        val factDao = FakeFactDao()
        val episodeDao = FakeEpisodeDao()
        val store = MemoryStore(factDao, episodeDao, migrationRoot = tmp.root)

        // Facts and episodes flowed into the DAOs.
        assertEquals(2, factDao.all().size)
        assertEquals(1, episodeDao.all().size)

        // Public API sees them too (in-memory mirror was hydrated).
        assertEquals(2, store.allFacts().size)
        assertEquals("summary one", store.allEpisodes()[0].summary)
    }

    @Test fun `JSON files are renamed after migration so we don't re-ingest`() = runTest {
        val now = System.currentTimeMillis()
        seed(
            tmp.root,
            facts = listOf(SemanticFact("name", "Alice", FactCategory.OTHER, 1.0, null, now, now)),
            episodes = emptyList(),
        )
        val original = File(tmp.root, "facts.json")
        assertTrue(original.exists())

        MemoryStore(FakeFactDao(), FakeEpisodeDao(), migrationRoot = tmp.root)

        assertFalse("original facts.json should be renamed", original.exists())
        val migrated = tmp.root.listFiles()?.firstOrNull { it.name.startsWith("facts.json.migrated.") }
        assertTrue("a renamed forensic copy should remain", migrated != null && migrated.exists())
    }

    @Test fun `migration is idempotent — second store with stale json doesn't double-insert`() = runTest {
        val now = System.currentTimeMillis()
        val factDao = FakeFactDao()
        val episodeDao = FakeEpisodeDao()
        seed(
            tmp.root,
            facts = listOf(SemanticFact("name", "Alice", FactCategory.OTHER, 1.0, null, now, now)),
            episodes = emptyList(),
        )
        // First store: ingests, renames JSON, leaves DAO with 1 row.
        MemoryStore(factDao, episodeDao, migrationRoot = tmp.root)
        // If a stale facts.json reappeared, we still wouldn't double-insert
        // because the migration checks DAO.empty() first. Simulate by
        // re-seeding the JSON.
        seed(tmp.root, facts = listOf(SemanticFact("name", "Bob", FactCategory.OTHER, 1.0, null, now, now)), episodes = emptyList())
        MemoryStore(factDao, episodeDao, migrationRoot = tmp.root)

        // DAO still has the original row, not "Bob" from the second seed.
        assertEquals(1, factDao.all().size)
        assertEquals("Alice", factDao.all()[0].value)
    }

    @Test fun `null migrationRoot skips migration entirely`() = runTest {
        val factDao = FakeFactDao()
        val episodeDao = FakeEpisodeDao()
        // No JSON files; migrationRoot null → no work happens.
        val store = MemoryStore(factDao, episodeDao, migrationRoot = null)
        assertEquals(0, store.allFacts().size)
        assertEquals(0, store.allEpisodes().size)
    }
}
