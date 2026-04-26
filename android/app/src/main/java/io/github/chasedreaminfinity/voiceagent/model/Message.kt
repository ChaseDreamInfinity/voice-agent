package io.github.chasedreaminfinity.voiceagent.model

import java.util.UUID

data class Message(
    val id: String = UUID.randomUUID().toString(),
    val role: Role,
    val text: String,
) {
    enum class Role { USER, ASSISTANT }
}
