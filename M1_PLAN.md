# M1 plan: real providers

Status: draft, 2026-12-22, for review. Follows the M0 retrospective
([docs/M0_RETROSPECTIVE.md](docs/M0_RETROSPECTIVE.md)). No M1 code before this plan is agreed.

## Goal

A developer can run a SIG agent against a real model: OpenAI, or any server exposing the OpenAI-compatible
Chat Completions API (DeepSeek, Ollama, vLLM, LM Studio and others), with streaming, tool calls, usage,
sensible error handling, and cancellation that closes the HTTP connection.

## Change from the roadmap

The roadmap's M1 named one first-party adapter, Anthropic or OpenAI. This plan makes the first adapter
**OpenAI-compatible** (issue #25), with OpenAI as its reference: one adapter reaches the most models, including
free local ones. The native Anthropic adapter moves to M3 (issue #17). Gemini stays unscheduled (#21).

## In scope

- SPI changes M0 showed are needed before any real provider: stop reasons, error categories with backoff,
  usage breakdown, and provider state on assistant turns.
- The HTTP port and an http4s Ember implementation.
- A provider conformance suite on fixtures.
- The OpenAI-compatible adapter, in a new module `sig-openai`.
- A minimal ADR-0009: a few common options and model capabilities.
- Decisions on ADR-0011 (schema derivation) and ADR-0012 (adapting other libraries).

## Out of scope

Structured output (M2), a second native adapter (M3), multimodal content (#19), publishing (M4), and
everything in the vision's later phases.

## Increments

Each increment is one commit and one pull request, reviewed before the next.

| # | Increment | Issues | Acceptance |
|---|---|---|---|
| 1 | **Stop reasons and usage breakdown.** `Completed` carries a stop reason (end, output cap, tool use, content filter, refusal, other); usage gains optional cached, cache-write and reasoning tokens. | #11, #14 | Machine properties: a truncated answer is reported as truncated, not as success; budgets count the documented total; codecs and replay updated. |
| 2 | **Error categories and backoff.** `ModelError` gains a category (authentication, rate limit, overload, context too long, invalid request, other) and a retry-after hint. The machine waits between retries through a timer command and observation, so replay stays deterministic. | #12 | Retries back off exponentially, respect retry-after, count against the deadline; non-retryable categories fail at once; `TestControl` tests. |
| 3 | **Provider state on assistant turns.** An ADR, then an opaque, provider-tagged field on assistant messages, carried through the tool loop and journalled. | #10 | The machine returns the state to the next call unchanged; property tests; replay. |
| 4 | **HTTP port.** `HttpPort` with request and streamed response; an http4s Ember implementation owned by a `Resource`; server-sent events parsed as an FS2 stream. | #7 | Against a local test server: streaming works; cancelling a run mid-stream closes the connection; timeouts. No external network. |
| 5 | **Conformance suite.** A fixture format (status, headers, body or SSE events) and shared checks: one completion, assembled tool calls, usage, stop reason, error categories, cancellation releases the connection. | #9 | The suite runs offline and fails a deliberately broken adapter. |
| 6 | **OpenAI-compatible adapter.** Request mapping (messages, tools, tool results, max tokens), SSE parsing, tool-call delta assembly, usage (`stream_options.include_usage`), error mapping; configurable base URL, API key and model; a small set of server profiles for known differences. | #25 | Passes the conformance suite on fixtures. An example runs against a local Ollama when one is available (manual, not in CI). |
| 7 | **Options and capabilities (minimal ADR-0009).** Temperature, top-p, tool choice; capabilities (tools, streaming, usage reporting) as data on the model. | #13 | An agent with tools is refused for a model without tool support before any request; unsupported options fail early. |
| 8 | **Decisions.** ADR-0011 (schema derivation, with a prototype) and ADR-0012 (sttp-ai and llm4s), after talking to the sttp-ai maintainers. | #5, #6 | Both ADRs decided. |
| 9 | **Demo and retrospective.** The support agent runs against a real model through the adapter (manual), and offline on fixtures (CI). README model-support table updated to what passes the suite. | | Retrospective written; M2 plan drafted. |

Increments 1 to 3 change `sig-core` and break the API (pre-release). 4 and 5 can start in parallel with 1 to 3.

## Honesty about fixtures

Until live smoke tests exist (#28, M4), fixtures are written from the providers' published API references and
from recordings made by hand against real servers. The README will say which servers were checked by hand and
when. "Compatible" will mean "passes the suite on its fixtures", not "works with every server".

## Exit criteria

1. All increment acceptance tests pass in CI, with no network access.
2. The adapter passes the conformance suite; at least OpenAI and Ollama were checked by hand against real servers.
3. ADR-0009 (minimal), ADR-0011 and ADR-0012 decided; the provider-state ADR written.
4. The review agrees M2 can start.

## Estimate

About 4 to 5 weeks for one or two engineers, assuming reviews add about a third (the M0 lesson).

## Risks

- **"Compatible" servers differ** in tool-call streaming, usage reporting and error bodies. Mitigation: server
  profiles and per-server fixtures; claim only what was checked.
- **Streaming and cancellation interact badly.** Mitigation: increment 4 proves connection closing first.
- **SPI churn.** Mitigation: SPI changes come first (increments 1 to 3), before any adapter depends on them.
- **No API keys in CI.** Mitigation: fixtures in CI; live checks manual until #28.
