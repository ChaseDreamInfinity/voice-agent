package io.github.chasedreaminfinity.voiceagent

import android.app.Application
import android.content.Context
import io.github.chasedreaminfinity.voiceagent.engine.AgentEngine
import io.github.chasedreaminfinity.voiceagent.engine.LlmEngine
import io.github.chasedreaminfinity.voiceagent.engine.Models
import io.github.chasedreaminfinity.voiceagent.memory.MemoryStore
import io.github.chasedreaminfinity.voiceagent.tools.BuiltinTools
import io.github.chasedreaminfinity.voiceagent.tools.MemoryTools
import io.github.chasedreaminfinity.voiceagent.ui.chat.ChatViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class VoiceAgentApp : Application() {

    lateinit var llm: LlmEngine
        private set
    lateinit var memory: MemoryStore
        private set
    lateinit var agent: AgentEngine
        private set

    // App-scoped IO supervisor used for one-shot startup work (memory
    // embedding backfill). Survives configuration changes; never cancelled
    // explicitly because the process death implicitly cancels it.
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()

        // Restore the user's last-picked model BEFORE constructing the engine
        // so LlmEngine.initialize() reads the correct profile via Models.current.
        val savedFileName = getSharedPreferences(ChatViewModel.PREFS, Context.MODE_PRIVATE)
            .getString(ChatViewModel.PREF_ACTIVE_MODEL, null)
        Models.all.firstOrNull { it.fileName == savedFileName }?.let { Models.current = it }

        llm = LlmEngine(this)
        memory = MemoryStore.create(this)
        agent = AgentEngine(
            llm = llm,
            toolSets = listOf(BuiltinTools(this), MemoryTools(memory)),
            memory = memory,
        )

        // Backfill embeddings for any rows that don't have them — covers
        // facts/episodes that came over from the JSON migration and any
        // rows written before the encoder model was pushed to the
        // device. Idempotent and bounded; runs on IO so it doesn't
        // block onCreate. No-op if the encoder isn't loaded yet.
        appScope.launch { memory.ensureEmbeddingsBackfilled() }
    }
}
