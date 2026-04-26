# Architecture diagrams

Hand-crafted SVGs in the app's Nordic palette. Open in any browser, in VS Code's SVG preview, or via `open <file>.svg` on macOS.

## 01 · Data flow

[`01-data-flow.svg`](01-data-flow.svg)

A single voice turn from mic press to streaming response in the UI bubble. Five stages: User → SpeechEngine → AgentEngine → LlmEngine → ChatScreen. Happy path only — no tool calls. (Push-to-talk shape; voice-conversation mode adds a `TtsEngine` fan-out off the streamed tokens and an `onDone` re-arm of `SpeechEngine` that this diagram doesn't depict.)

![data flow](01-data-flow.svg)

## 02 · Tool-call loop

[`02-tool-call-loop.svg`](02-tool-call-loop.svg)

What happens when the model decides to call a tool mid-stream: the LiteRT-LM SDK detects the tool call inside the `Message` it streams back, reflects on the `@Tool`-annotated method matching the call's name, invokes it, and feeds the return value as a `Content.ToolResponse` for the model to continue from. AgentEngine and LlmEngine don't see the wire format — `automaticToolCalling = true` on `ConversationConfig` keeps the loop entirely inside the SDK. The loop arrow back to `LlmEngine` is the whole point.

![tool-call loop](02-tool-call-loop.svg)

## 03 · Modules

[`03-modules.svg`](03-modules.svg)

Layered architecture. UI on top, platform on bottom, dependencies point downward. Engine layer has zero Android UI deps and is unit-testable on the JVM. Manual DI via `VoiceAgentApp` because Hilt is incompatible with the Kotlin 2.3 required by litertlm 0.10.2.

![modules](03-modules.svg)

---

## Visual language

Shared across all three diagrams:

- **Palette:** Nordic — `#FAF7F2` cream background, `#F2EDE3` linen card fills, `#1F1D1A` graphite text, `#6E6A62` dim graphite for sub-labels.
- **Accent stripes** (left edge or top of cards) encode role:
  - `#B07A65` terracotta — user / entry-exit
  - `#3F5043` forest — LLM / agent / model runtime
  - `#6E6A62` graphite-dim — Android SDK
  - `#E5C8A8` warm sand — internal / data / utility
- **Typography:** Fraunces SemiBold for titles, Inter for everything else. Falls back gracefully to system serif/sans if those families aren't installed.
- **Lines:** 1.5 px hairlines for card borders and connectors; 2.2 px forest for the loop-back arrow in diagram 02 (the most important relationship).

To edit, hand-edit the SVG XML. There are no source/template files — the SVGs are the source.
