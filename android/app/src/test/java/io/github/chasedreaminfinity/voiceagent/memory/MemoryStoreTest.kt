package io.github.chasedreaminfinity.voiceagent.memory

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MemoryStoreTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test fun `upsertFact persists across instances`() = runTest {
        val a = MemoryStore(tmp.root)
        a.upsertFact("name", "Alice", FactCategory.DEMOGRAPHICS)

        val b = MemoryStore(tmp.root)
        val facts = b.allFacts()
        assertEquals(1, facts.size)
        assertEquals("name", facts[0].key)
        assertEquals("Alice", facts[0].value)
        assertEquals(FactCategory.DEMOGRAPHICS, facts[0].category)
    }

    @Test fun `upsertFact on same key replaces value`() = runTest {
        val s = MemoryStore(tmp.root)
        s.upsertFact("employer", "Acme")
        s.upsertFact("employer", "Globex", FactCategory.DEMOGRAPHICS)

        val facts = s.allFacts()
        assertEquals(1, facts.size)
        assertEquals("Globex", facts[0].value)
        assertEquals(FactCategory.DEMOGRAPHICS, facts[0].category)
    }

    @Test fun `forgetFact removes and reports`() = runTest {
        val s = MemoryStore(tmp.root)
        s.upsertFact("nickname", "Ali")
        assertTrue(s.forgetFact("nickname"))
        assertFalse(s.forgetFact("nickname"))
        assertEquals(0, s.allFacts().size)
    }

    @Test fun `working notes are session-scoped`() = runTest {
        val s = MemoryStore(tmp.root)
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
        val first = MemoryStore(tmp.root)
        val orphaned = first.startSession()
        // Reload from disk WITHOUT calling endSession on the prior
        // instance — mirrors a crashed process.
        val second = MemoryStore(tmp.root)
        second.startSession()
        assertTrue(
            "orphan should be removed",
            second.allEpisodes().none { it.sessionId == orphaned },
        )
    }

    @Test fun `startSession also drops cleanly-ended-but-summary-null rows`() = runTest {
        // The "summary-null" cleanup catches two failure modes in one
        // sweep — both pure orphans (above) and sessions where
        // endSession ran but the summary task was interrupted.
        val first = MemoryStore(tmp.root)
        val ended = first.startSession()
        first.endSession()
        // Note: no setSessionSummary — mirrors "summary task got
        // interrupted before it finished". endedAt is set; summary null.

        val second = MemoryStore(tmp.root)
        second.startSession()
        assertTrue(
            "summary-null cleanly-ended row should still be removed",
            second.allEpisodes().none { it.sessionId == ended },
        )
    }

    @Test fun `recentEpisodes excludes current and unsummarized`() = runTest {
        val s = MemoryStore(tmp.root)

        // Past session — completed and summarized.
        val past = s.startSession()
        s.endSession()
        s.setSessionSummary(past, "The user said hi.", emptyList(), emptyList())

        // Current session — should be excluded from "recent".
        s.startSession()
        assertEquals(1, s.recentEpisodes().size)
        assertEquals("The user said hi.", s.recentEpisodes()[0].summary)
    }

    @Test fun `buildContext returns null when nothing stored`() {
        val s = MemoryStore(tmp.root)
        assertNull(s.buildContext())
    }

    @Test fun `buildContext renders facts grouped by category`() = runTest {
        val s = MemoryStore(tmp.root)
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
        val s = MemoryStore(tmp.root)
        val past = s.startSession()
        s.endSession()
        s.setSessionSummary(past, "The user discussed Hawaii.", emptyList(), emptyList())
        s.startSession()  // current session — excluded from retrieval

        val ctx = s.buildContext()!!
        assertTrue(ctx.contains("[Recent conversations]"))
        assertTrue(ctx.contains("The user discussed Hawaii."))
    }

    @Test fun `buildContext includes working notes when present`() = runTest {
        val s = MemoryStore(tmp.root)
        s.startSession()
        s.noteWorking("mood", "in a hurry")

        val ctx = s.buildContext()!!
        assertTrue(ctx.contains("[Current session notes]"))
        assertTrue(ctx.contains("mood: in a hurry"))
    }
}
