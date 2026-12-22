# Model integration

How SIG talks to language models today, how to connect your own, and what the current interface cannot yet
express. Status: 2026-12-22, after M0 increment 8. **The only model implementation that ships is the scripted
model in `sig-testkit`.** Every provider below is planned, not implemented.

## 1. The SPI

A model is anything that implements one method:

```scala
trait ChatModel[F[_]]:
  def stream(call: ModelCall): Stream[F, ModelStreamEvent]
```

- `ModelCall` carries a `ModelRequest`: the instructions, the conversation (`Message.User`,
  `Message.Assistant` with its tool calls, `Message.ToolResult`) and the tools as `ToolSpec`s (name,
  description, JSON Schema). It also carries `maxOutputTokens`, the cap the provider must apply.
- The stream emits `ModelStreamEvent.Chunk(ModelChunk.Text(delta))` and
  `Chunk(ModelChunk.ToolCallChunk(call))` for each complete tool call, then exactly one
  `Completed(usage)`.

The contract (enforced by `ModelObservations`, which turns the stream into journalled observations):

1. Emit chunks, then exactly one `Completed`. A stream that ends without it is a retryable truncation.
2. Acquire per-call resources inside the stream (`Stream.resource`), so cancelling the run closes them.
   Long-lived resources (an HTTP client) belong to whoever builds the model, typically a
   `Resource[F, ChatModel[F]]`.
3. Report known failures by raising `ModelCallException(ModelError(message, retryable))`. Any other
   exception is a non-retryable failure.
4. Never retry inside the stream. Retries are the machine's decision and count against the run's budget.
5. Assemble streamed tool-call arguments yourself and emit each call once, complete. Call ids must be
   non-empty and unique within the conversation; synthesize them deterministically if the provider gives none.
6. Report usage if the provider does. Otherwise SIG estimates it and counts the estimate against budgets.

A non-streaming endpoint fits by emitting its whole response as chunks followed by `Completed`.
[`CustomModel.scala`](../modules/examples/src/main/scala/sig/examples/CustomModel.scala) shows that adapter
and runs in CI.

Everything else (agent loop, approvals, budgets, retries, cancellation, replay) is provider-independent: it
lives in the pure machine and the interpreter, never in the adapter.

## 2. Review against the target ecosystem

The goal is that a developer can use the model they prefer: OpenAI, Anthropic, Google Gemini, DeepSeek,
Mistral, Ollama and other local models, OpenAI-compatible endpoints, and custom implementations. The SPI is
small enough that each of these can be adapted for **text and tool calling**. What follows is what each
would need, and where the current types fall short.

| Target | Fits today (text and tools) | Needs work in the adapter | Blocked by the current types |
|---|---|---|---|
| OpenAI | Yes | Assemble streamed argument fragments; request usage in streams | Reasoning items that must be passed back; refusals; stop reason; cached tokens |
| Anthropic | Yes | Map content blocks; tool results as user-turn blocks | Thinking blocks and their signatures, which must be returned with tool use; prompt-cache controls and cache token counts |
| Google Gemini | Yes, with care | Synthesize call ids when absent; translate JSON Schema to Gemini's OpenAPI subset | Thought signatures that must be returned with function calls |
| DeepSeek | Yes (OpenAI-compatible) | Drop `reasoning_content` from history | Reasoning text cannot be surfaced or recorded |
| Mistral | Yes (OpenAI-like) | Tool call ids have a fixed format; ids from another provider's history must be mapped | Nothing beyond the cross-cutting gaps |
| Ollama and local models | Partly | Many models lack tool calling, or emit calls as text | No way to declare or check capabilities |
| OpenAI-compatible endpoints (vLLM, LM Studio, gateways) | Partly | Fidelity varies: tool-call streaming, usage reporting | Same as OpenAI |
| Custom | Yes | Implement `ChatModel` | Same cross-cutting gaps |

### Cross-cutting limitations

These are architectural, not adapter work. They are listed by expected impact, and none is fixed yet:

1. **No opaque provider state on assistant turns.** Anthropic thinking signatures, Gemini thought signatures
   and OpenAI reasoning items must be sent back on the next call when tools are used. `Message.Assistant`
   holds only text and tool calls, so reasoning models with tools cannot be supported correctly. This needs
   a journalled, provider-tagged, opaque field, and a decision on how replay and the transcript treat it.
2. **Text-only messages.** No images, audio or files in user messages or tool results.
3. **No stop reason.** `Completed` cannot say "hit the output cap", "content filtered" or "refused", so an
   answer cut off by `maxOutputTokens` looks like a complete one.
4. **Coarse errors and immediate retries.** `ModelError` has a message and a `retryable` flag only: no
   category (authentication, rate limit, context too long) and no retry-after hint. The machine retries at
   once, without backoff.
5. **No per-call options or capabilities.** Temperature, tool choice, response format, reasoning effort and
   caching cannot be passed, and an agent with tools cannot be rejected up front for a model without tool
   support. ADR-0009 (typed provider options and runtime capabilities) is the planned answer.
6. **Usage is two numbers.** Cached, cache-write and reasoning tokens are not distinguished, so cost and
   budget accounting will be wrong for providers that bill them differently.
7. **Token estimation is rough.** When a provider reports no usage, SIG estimates about four characters per
   token, which undercounts many non-English languages.
8. **Schema dialects.** Tool schemas are hand-written JSON Schema (ADR-0011 is undecided). Each adapter must
   translate to its provider's dialect, and strict-mode requirements differ.
9. **Provider-assigned call ids are kept in the transcript.** Moving a conversation between providers may
   need id rewriting; the continuation API that would own this is deferred (ADR-0017).

Out of scope for the SPI today: embeddings, structured output (planned for M2), realtime audio.

## 3. Writing an adapter today

1. Build the client as a `Resource`, and the model from it: `Resource[F, ChatModel[F]]`.
2. Map `ModelRequest` to the provider request: instructions to the system prompt, messages in order, each
   `ToolResult` matched to its call id, tools as the provider's function definitions, `maxOutputTokens` to
   the provider's output limit.
3. Map the response stream to chunks and one `Completed`, following the contract above.
4. Classify errors: rate limits, overload and timeouts as `retryable = true`; invalid requests and
   authentication failures as `false`.
5. Test it offline: record provider responses as fixtures and check the emitted events. A shared conformance
   suite is planned for M1.

When you hit one of the limitations above, please open an issue: they are being prioritised by real use.
