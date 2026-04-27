package io.github.chasedreaminfinity.voiceagent.engine

/**
 * One past turn of the conversation, fed to LiteRT-LM as `initialMessages`
 * on every new turn so the model sees the dialogue history. Carries an
 * optional [image] so vision turns can be referenced again later — when
 * the user asks "and what about that part?" without re-pointing the
 * camera, the prior frame is still in scope.
 *
 * The `equals` / `hashCode` / `copy` that `data class` synthesises for
 * [image] all use `ByteArray`'s reference identity, not content equality.
 * We never compare `HistoryTurn` instances for content equality (history is
 * append-only and never deduplicated) and `copy` is never used to mutate an
 * image, so the synthesised behaviour is fine. `@Suppress("ArrayInDataClass")`
 * acknowledges the lint warning for the same reason. If a future test needs
 * deep equality, override the methods then rather than now.
 */
@Suppress("ArrayInDataClass")
data class HistoryTurn(
    val user: String,
    val assistant: String,
    val image: ByteArray? = null,
)
