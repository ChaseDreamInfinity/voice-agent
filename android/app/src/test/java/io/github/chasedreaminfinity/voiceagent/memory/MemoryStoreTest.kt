package io.github.chasedreaminfinity.voiceagent.memory

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryStoreTest {

    /**
     * Build a `MemoryStore` backed by fresh in-memory fakes. Used at the
     * start of each test to get an isolated store. To simulate a process
     * restart against the same persisted state, build two stores that
     * share the same DAO instances (see the orphan-GC tests below).
     */
    private fun freshStore(
        factDao: FakeFactDao = FakeFactDao(),
        episodeDao: FakeEpisodeDao = FakeEpisodeDao(),
        encoder: io.github.chasedreaminfinity.voiceagent.memory.embeddings.Encoder? = null,
    ) = MemoryStore(factDao = factDao, episodeDao = episodeDao, encoder = encoder)

    @Test fun `upsertFact persists across instances`() = runTest {
        val factDao = FakeFactDao()
        val episodeDao = FakeEpisodeDao()
        val a = freshStore(factDao, episodeDao)
        a.upsertFact("name", "Alice", FactCategory.DEMOGRAPHICS)

        // Construct a "new" store against the same DAOs — mirrors
        // process restart (Room would re-read from the same DB file).
        val b = freshStore(factDao, episodeDao)
        val facts = b.allFacts()
        assertEquals(1, facts.size)
        assertEquals("name", facts[0].key)
        assertEquals("Alice", facts[0].value)
        assertEquals(FactCategory.DEMOGRAPHICS, facts[0].category)
    }

    @Test fun `upsertFact on same key replaces value`() = runTest {
        val s = freshStore()
        s.upsertFact("employer", "Acme")
        s.upsertFact("employer", "Globex", FactCategory.DEMOGRAPHICS)

        val facts = s.allFacts()
        assertEquals(1, facts.size)
        assertEquals("Globex", facts[0].value)
        assertEquals(FactCategory.DEMOGRAPHICS, facts[0].category)
    }

    @Test fun `forgetFact removes and reports`() = runTest {
        val s = freshStore()
        s.upsertFact("nickname", "Ali")
        assertTrue(s.forgetFact("nickname"))
        assertFalse(s.forgetFact("nickname"))
        assertEquals(0, s.allFacts().size)
    }

    @Test fun `working notes are session-scoped`() = runTest {
        val s = freshStore()
        s.startSession()
        s.noteWorking("mood", "stressed")
        assertEquals(1, s.workingNotes().size)

        // New session clears working memory
        s.endSession()
        s.startSession()
        assertEquals(0, s.workingNotes().size)
    }

    @Test fun `startSession drops summary-less rows`() = runTest {
        // Simulate a prior process death: a session was started but
        // endSession + summarization never ran (app crash, swipe-away,
        // or interrupted summary task). On the next startSession the
        // orphan should disappear from disk — it has no retrieval
        // value (recentEpisodes already filters summary == null) and
        // contributes nothing but noise.
        val factDao = FakeFactDao()
        val episodeDao = FakeEpisodeDao()
        val first = freshStore(factDao, episodeDao)
        val orphaned = first.startSession()
        // New store sees the same DAOs — mirrors process restart.
        val second = freshStore(factDao, episodeDao)
        second.startSession()
        assertTrue(
            "orphan should be removed",
            second.allEpisodes().none { it.sessionId == orphaned },
        )
    }

    @Test fun `startSession also drops cleanly-ended-but-summary-null rows`() = runTest {
        val factDao = FakeFactDao()
        val episodeDao = FakeEpisodeDao()
        val first = freshStore(factDao, episodeDao)
        val ended = first.startSession()
        first.endSession()
        // No setSessionSummary — mirrors "summary task got interrupted".

        val second = freshStore(factDao, episodeDao)
        second.startSession()
        assertTrue(
            "summary-null cleanly-ended row should still be removed",
            second.allEpisodes().none { it.sessionId == ended },
        )
    }

    @Test fun `recentEpisodes excludes current and unsummarized`() = runTest {
        val s = freshStore()

        // Past session — completed and summarized.
        val past = s.startSession()
        s.endSession()
        s.setSessionSummary(past, "The user said hi.", emptyList(), emptyList())

        // Current session — should be excluded from "recent".
        s.startSession()
        assertEquals(1, s.recentEpisodes().size)
        assertEquals("The user said hi.", s.recentEpisodes()[0].summary)
    }

    @Test fun `buildContext returns null when nothing stored`() = runTest {
        val s = freshStore()
        assertNull(s.buildContext())
    }

    @Test fun `buildContext renders facts grouped by category`() = runTest {
        val s = freshStore()
        s.upsertFact("name", "Alice", FactCategory.DEMOGRAPHICS)
        s.upsertFact("employer", "Globex", FactCategory.DEMOGRAPHICS)
        s.upsertFact("favorite_food", "Thai curry", FactCategory.PREFERENCES)

        val ctx = s.buildContext()
        assertNotNull(ctx)
        assertTrue(ctx!!.contains("[What you know about the user]"))
        assertTrue(ctx.contains("Demographics"))
        assertTrue(ctx.contains("name: Alice"))
        assertTrue(ctx.contains("employer: Globex"))
        assertTrue(ctx.contains("Preferences"))
        assertTrue(ctx.contains("favorite_food: Thai curry"))
        assertTrue(ctx.contains("[End of memory]"))
    }

    @Test fun `buildContext includes recent episode summaries`() = runTest {
        val s = freshStore()
        val past = s.startSession()
        s.endSession()
        s.setSessionSummary(past, "The user discussed Hawaii.", emptyList(), emptyList())
        s.startSession()  // current session — excluded from retrieval

        val ctx = s.buildContext()!!
        assertTrue(ctx.contains("[Recent conversations]"))
        assertTrue(ctx.contains("The user discussed Hawaii."))
    }

    @Test fun `buildContext includes working notes when present`() = runTest {
        val s = freshStore()
        s.startSession()
        s.noteWorking("mood", "in a hurry")

        val ctx = s.buildContext()!!
        assertTrue(ctx.contains("[Current session notes]"))
        assertTrue(ctx.contains("mood: in a hurry"))
    }

    // -------- semantic retrieval --------

    @Test fun `recallFacts returns most relevant first`() = runTest {
        val s = freshStore(encoder = FakeEncoder())
        s.upsertFact("employer", "Globex", FactCategory.DEMOGRAPHICS)
        s.upsertFact("favorite_food", "Thai curry", FactCategory.PREFERENCES)
        s.upsertFact("nickname", "Ali")

        val hits = s.recallFacts("where do I work employer", k = 2)
        assertTrue(
            "employer should top the list (shares tokens with the query)",
            hits.firstOrNull()?.key == "employer",
        )
    }

    @Test fun `recallFacts is empty without an encoder`() = runTest {
        val s = freshStore()  // encoder = null
        s.upsertFact("employer", "Globex", FactCategory.DEMOGRAPHICS)
        assertEquals(emptyList<SemanticFact>(), s.recallFacts("employer", k = 3))
    }

    @Test fun `buildContext with query filters to top-k facts`() = runTest {
        val s = freshStore(encoder = FakeEncoder())
        repeat(20) { i -> s.upsertFact("topic_$i", "value $i") }

        val ctx = s.buildContext(query = "topic_3")!!
        // K_FACTS = 8 hardcap; query carries one strong signal so we
        // expect at most 8 facts in the rendered block.
        val factLines = ctx.lines().count { it.trimStart().startsWith("topic_") }
        assertTrue("rendered $factLines facts; expected <= 8 (K_FACTS)", factLines <= 8)
    }

    @Test fun `buildContext without query falls back to dump-all even with encoder`() = runTest {
        val s = freshStore(encoder = FakeEncoder())
        repeat(12) { i -> s.upsertFact("topic_$i", "value $i") }
        val ctx = s.buildContext(query = null)!!
        val factLines = ctx.lines().count { it.trimStart().startsWith("topic_") }
        assertEquals("query=null should dump all 12", 12, factLines)
    }

    @Test fun `buildContext renders age and confidence suffix on each fact line`() = runTest {
        val s = freshStore()
        s.upsertFact("name", "Alice", FactCategory.DEMOGRAPHICS, confidence = 1.0)
        val ctx = s.buildContext()!!
        // ◆◆◆ glyph is reserved for confidence ≥ 0.9.
        assertTrue("expected high-confidence glyph", ctx.contains("◆◆◆"))
        assertTrue("expected today age tag", ctx.contains("today"))
    }
}
