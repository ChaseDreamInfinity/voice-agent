package io.github.chasedreaminfinity.voiceagent

import android.app.Application
import io.github.chasedreaminfinity.voiceagent.engine.AgentEngine
import io.github.chasedreaminfinity.voiceagent.engine.LlmEngine
import io.github.chasedreaminfinity.voiceagent.tools.BuiltinTools

class VoiceAgentApp : Application() {

    lateinit var llm: LlmEngine
        private set
    lateinit var agent: AgentEngine
        private set

    override fun onCreate() {
        super.onCreate()
        llm = LlmEngine(this)
        agent = AgentEngine(llm).also { BuiltinTools(it).register() }
    }
}
