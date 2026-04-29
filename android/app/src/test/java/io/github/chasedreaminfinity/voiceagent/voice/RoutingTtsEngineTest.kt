package io.github.chasedreaminfinity.voiceagent.voice

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class RoutingTtsEngineTest {

    /** Test double — records every TTS call. */
    private class FakeTts(
        var initResult: Boolean = true,
        var localeResult: Boolean = true,
    ) : TtsEngineApi {
        var initCalls = 0
        var setLanguageTagCalls = mutableListOf<String>()
        var setLanguageCalls = mutableListOf<Locale>()
        var speakCalls = mutableListOf<Pair<String, Boolean>>()
        var stopCalls = 0
        var shutdownCalls = 0
        var doneCallback: (() -> Unit)? = null

        override suspend fun initialize(): Boolean {
            initCalls++
            return initResult
        }

        override fun setLanguage(locale: Locale): Boolean {
            setLanguageCalls += locale
            return localeResult
        }

        override fun setLanguageTag(tag: String): Boolean {
            setLanguageTagCalls += tag
            return localeResult
        }

        override fun speak(chunk: String, isLast: Boolean) {
            speakCalls += chunk to isLast
        }

        override fun stop() {
            stopCalls++
        }

        override fun setOnDone(callback: () -> Unit) {
            doneCallback = callback
        }

        override fun shutdown() {
            shutdownCalls++
        }
    }

    private fun newRouter(
        systemInit: Boolean = true,
        kokoroInit: Boolean = true,
        kokoroEnabled: Boolean = true,
    ): Triple<RoutingTtsEngine, FakeTts, FakeTts> {
        val sys = FakeTts(initResult = systemInit)
        val kok = FakeTts(initResult = kokoroInit)
        // Tests default to kokoroEnabled = true so the existing routing
        // assertions exercise both engines. The production default is
        // false (see RoutingTtsEngine.KOKORO_ENABLED). The two
        // "feature flag" tests below explicitly pass kokoroEnabled = false.
        return Triple(RoutingTtsEngine(sys, kok, kokoroEnabled = kokoroEnabled), sys, kok)
    }

    /**
     * 4-engine variant for ElevenLabs routing tests. Returns the router
     * plus all three fakes so assertions can target the right one.
     */
    private fun newRouterWithEleven(
        systemInit: Boolean = true,
        kokoroInit: Boolean = true,
        elevenInit: Boolean = true,
        kokoroEnabled: Boolean = true,
        elevenLabsEnabled: Boolean = true,
    ): RouterPack {
        val sys = FakeTts(initResult = systemInit)
        val kok = FakeTts(initResult = kokoroInit)
        val eleven = FakeTts(initResult = elevenInit)
        val r = RoutingTtsEngine(
            systemTts = sys,
            kokoroTts = kok,
            elevenLabsTts = eleven,
            kokoroEnabled = kokoroEnabled,
            elevenLabsEnabled = elevenLabsEnabled,
        )
        return RouterPack(r, sys, kok, eleven)
    }

    private data class RouterPack(
        val router: RoutingTtsEngine,
        val sys: FakeTts,
        val kok: FakeTts,
        val eleven: FakeTts,
    )

    @Test
    fun `initialize runs both children and reports system result`() = runBlocking {
        val (router, sys, kok) = newRouter()
        assertTrue(router.initialize())
        assertEquals(1, sys.initCalls)
        assertEquals(1, kok.initCalls)
    }

    @Test
    fun `initialize returns false when system tts fails even if kokoro is up`() = runBlocking {
        val (router, sys, kok) = newRouter(systemInit = false, kokoroInit = true)
        assertFalse(router.initialize())
        assertEquals(1, sys.initCalls)
        assertEquals(1, kok.initCalls)
    }

    @Test
    fun `english tag routes to kokoro when available`() = runBlocking {
        val (router, sys, kok) = newRouter()
        router.initialize()
        router.setLanguageTag("en")
        router.speak("hello", isLast = true)
        assertEquals(listOf("hello" to true), kok.speakCalls)
        assertTrue(sys.speakCalls.isEmpty())
        assertEquals(listOf("en"), kok.setLanguageTagCalls)
    }

    @Test
    fun `english region tag routes to kokoro`() = runBlocking {
        val (router, sys, kok) = newRouter()
        router.initialize()
        router.setLanguageTag("en-US")
        router.speak("hi", isLast = false)
        assertEquals(1, kok.speakCalls.size)
        assertTrue(sys.speakCalls.isEmpty())
    }

    @Test
    fun `english tag routes to system when kokoro init failed`() = runBlocking {
        val (router, sys, kok) = newRouter(kokoroInit = false)
        router.initialize()
        router.setLanguageTag("en")
        router.speak("hello", isLast = true)
        assertEquals(listOf("hello" to true), sys.speakCalls)
        assertTrue(kok.speakCalls.isEmpty())
    }

    @Test
    fun `chinese tag routes to system always`() = runBlocking {
        val (router, sys, kok) = newRouter()
        router.initialize()
        router.setLanguageTag("zh")
        router.speak("你好", isLast = true)
        assertEquals(listOf("你好" to true), sys.speakCalls)
        assertTrue(kok.speakCalls.isEmpty())
    }

    @Test
    fun `japanese tag routes to system`() = runBlocking {
        val (router, sys, kok) = newRouter()
        router.initialize()
        router.setLanguageTag("ja")
        router.speak("こんにちは", isLast = false)
        assertEquals(1, sys.speakCalls.size)
        assertTrue(kok.speakCalls.isEmpty())
    }

    @Test
    fun `setLanguage Locale routes by language code`() = runBlocking {
        val (router, sys, kok) = newRouter()
        router.initialize()
        router.setLanguage(Locale.US)
        router.speak("hi", isLast = false)
        assertEquals(1, kok.speakCalls.size)
        router.setLanguage(Locale.SIMPLIFIED_CHINESE)
        router.speak("你好", isLast = false)
        assertEquals(1, sys.speakCalls.size)
    }

    @Test
    fun `language flip mid-conversation switches active engine`() = runBlocking {
        val (router, sys, kok) = newRouter()
        router.initialize()
        router.setLanguageTag("en")
        router.speak("hello", isLast = false)
        router.setLanguageTag("zh")
        router.speak("你好", isLast = true)
        assertEquals(listOf("hello" to false), kok.speakCalls)
        assertEquals(listOf("你好" to true), sys.speakCalls)
    }

    @Test
    fun `stop reaches the active engine only`() = runBlocking {
        val (router, sys, kok) = newRouter()
        router.initialize()
        router.setLanguageTag("en")
        router.stop()
        assertEquals(1, kok.stopCalls)
        assertEquals(0, sys.stopCalls)
    }

    @Test
    fun `setOnDone forwards to both children`() = runBlocking {
        val (router, sys, kok) = newRouter()
        var fired = 0
        router.setOnDone { fired++ }
        router.initialize()
        // Whichever child fires it, we observe via the same closure.
        sys.doneCallback?.invoke()
        assertEquals(1, fired)
        kok.doneCallback?.invoke()
        assertEquals(2, fired)
    }

    @Test
    fun `shutdown reaches both children`() = runBlocking {
        val (router, sys, kok) = newRouter()
        router.initialize()
        router.shutdown()
        assertEquals(1, sys.shutdownCalls)
        assertEquals(1, kok.shutdownCalls)
    }

    @Test
    fun `default active engine before initialize is system`() = runBlocking {
        val (router, sys, kok) = newRouter()
        // No initialize, no setLanguage — speak should still go somewhere
        // (the system fallback) so we don't hang the voice state machine.
        router.speak("hi", isLast = true)
        assertEquals(1, sys.speakCalls.size)
        assertTrue(kok.speakCalls.isEmpty())
    }

    // ------------------------ feature flag ------------------------

    @Test
    fun `kokoro init is skipped when feature flag is disabled`() = runBlocking {
        val (router, sys, kok) = newRouter(kokoroEnabled = false)
        assertTrue(router.initialize())
        assertEquals(1, sys.initCalls)
        // Kokoro's initialize() must not be called — saves the ~1 s
        // warm-up cost when the flag is off.
        assertEquals(0, kok.initCalls)
    }

    @Test
    fun `english routes to system when feature flag is disabled`() = runBlocking {
        val (router, sys, kok) = newRouter(kokoroEnabled = false)
        router.initialize()
        router.setLanguageTag("en")
        router.speak("hello", isLast = true)
        // English routing must fall through to system TTS — the flag
        // suppresses every Kokoro path.
        assertEquals(listOf("hello" to true), sys.speakCalls)
        assertTrue(kok.speakCalls.isEmpty())
    }

    // ------------------------ ElevenLabs routing ------------------------

    @Test
    fun `elevenlabs init runs whenever engine is provided`() = runBlocking {
        // Even with elevenLabsEnabled = false, the engine should still
        // initialize so a runtime toggle can flip it on without paying
        // init cost in the user-action path.
        val (_, _, _, eleven) = newRouterWithEleven(elevenLabsEnabled = false).let {
            it.router.initialize()
            it
        }
        assertEquals(1, eleven.initCalls)
    }

    @Test
    fun `english routes to elevenlabs when enabled`() = runBlocking {
        val pack = newRouterWithEleven()
        pack.router.initialize()
        pack.router.setLanguageTag("en")
        pack.router.speak("hello", isLast = true)
        assertEquals(listOf("hello" to true), pack.eleven.speakCalls)
        assertTrue(pack.kok.speakCalls.isEmpty())
        assertTrue(pack.sys.speakCalls.isEmpty())
    }

    @Test
    fun `non-english routes to elevenlabs when enabled`() = runBlocking {
        // ElevenLabs serves every locale via the multilingual model;
        // the routing layer must not gate by language when ElevenLabs
        // is available.
        val pack = newRouterWithEleven()
        pack.router.initialize()
        pack.router.setLanguageTag("zh")
        pack.router.speak("你好", isLast = true)
        assertEquals(listOf("你好" to true), pack.eleven.speakCalls)
        assertTrue(pack.sys.speakCalls.isEmpty())
        assertTrue(pack.kok.speakCalls.isEmpty())
    }

    @Test
    fun `english routes around elevenlabs when init failed`() = runBlocking {
        val pack = newRouterWithEleven(elevenInit = false)
        pack.router.initialize()
        pack.router.setLanguageTag("en")
        pack.router.speak("hello", isLast = true)
        // ElevenLabs failed init → fall to Kokoro for English.
        assertEquals(listOf("hello" to true), pack.kok.speakCalls)
        assertTrue(pack.eleven.speakCalls.isEmpty())
    }

    @Test
    fun `non-english falls to system when both elevenlabs and kokoro are out`() = runBlocking {
        val pack = newRouterWithEleven(elevenInit = false, kokoroInit = false)
        pack.router.initialize()
        pack.router.setLanguageTag("zh")
        pack.router.speak("你好", isLast = true)
        assertEquals(listOf("你好" to true), pack.sys.speakCalls)
    }

    @Test
    fun `elevenlabs disabled toggle routes to next-best engine`() = runBlocking {
        val pack = newRouterWithEleven(elevenLabsEnabled = false)
        pack.router.initialize()
        pack.router.setLanguageTag("en")
        pack.router.speak("hello", isLast = true)
        // Toggle off → English to Kokoro (kokoroEnabled defaults true in tests).
        assertEquals(listOf("hello" to true), pack.kok.speakCalls)
        assertTrue(pack.eleven.speakCalls.isEmpty())
    }

    @Test
    fun `sticky fallback routes rest of turn to system after elevenlabs failure`() = runBlocking {
        val pack = newRouterWithEleven()
        pack.router.initialize()
        pack.router.setLanguageTag("en")
        pack.router.speak("first", isLast = false)
        // Simulate ElevenLabs HTTP failure on the second sentence.
        pack.router.onElevenLabsFallback()
        pack.router.speak("second", isLast = false)
        pack.router.speak("third", isLast = true)
        // First sentence went to ElevenLabs; subsequent sentences route
        // to the next-best engine (Kokoro for English in this fixture).
        assertEquals(listOf("first" to false), pack.eleven.speakCalls)
        assertEquals(
            listOf("second" to false, "third" to true),
            pack.kok.speakCalls,
        )
    }

    @Test
    fun `sticky fallback for non-english routes to system`() = runBlocking {
        val pack = newRouterWithEleven()
        pack.router.initialize()
        pack.router.setLanguageTag("zh")
        pack.router.speak("first", isLast = false)
        pack.router.onElevenLabsFallback()
        pack.router.speak("second", isLast = true)
        // Kokoro is English-only, so a zh fallback skips it and lands
        // on system TTS.
        assertEquals(listOf("first" to false), pack.eleven.speakCalls)
        assertEquals(listOf("second" to true), pack.sys.speakCalls)
    }

    @Test
    fun `sticky fallback resets on next turn`() = runBlocking {
        val pack = newRouterWithEleven()
        pack.router.initialize()
        // Turn 1 — ElevenLabs fails after sentence 1.
        pack.router.setLanguageTag("en")
        pack.router.speak("t1-s1", isLast = false)
        pack.router.onElevenLabsFallback()
        pack.router.speak("t1-s2", isLast = true)
        // Turn 2 — first-sentence LID call clears the sticky flag.
        pack.router.setLanguageTag("en")
        pack.router.speak("t2-s1", isLast = true)
        // Turn 1 sentence 1 went to ElevenLabs; turn 1 sentence 2 fell
        // through to Kokoro; turn 2 sentence 1 went back to ElevenLabs.
        assertEquals(listOf("t1-s1" to false, "t2-s1" to true), pack.eleven.speakCalls)
        assertEquals(listOf("t1-s2" to true), pack.kok.speakCalls)
    }

    @Test
    fun `setOnDone forwards to all three children when elevenlabs is wired`() = runBlocking {
        val pack = newRouterWithEleven()
        var fired = 0
        pack.router.setOnDone { fired++ }
        pack.sys.doneCallback?.invoke()
        pack.kok.doneCallback?.invoke()
        pack.eleven.doneCallback?.invoke()
        assertEquals(3, fired)
    }

    @Test
    fun `shutdown reaches all three children`() = runBlocking {
        val pack = newRouterWithEleven()
        pack.router.initialize()
        pack.router.shutdown()
        assertEquals(1, pack.sys.shutdownCalls)
        assertEquals(1, pack.kok.shutdownCalls)
        assertEquals(1, pack.eleven.shutdownCalls)
    }
}
