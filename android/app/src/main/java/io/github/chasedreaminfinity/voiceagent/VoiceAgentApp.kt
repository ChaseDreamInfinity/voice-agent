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

class VoiceAgentApp : Application() {

    lateinit var llm: LlmEngine
        private set
    lateinit var memory: MemoryStore
        private set
    lateinit var agent: AgentEngine
        private set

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
    }
}
