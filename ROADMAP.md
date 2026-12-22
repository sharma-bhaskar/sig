# SIG roadmap

Status: draft, revised 2026-12-22 after M0. A hypothesis, not a commitment. Each milestone ends with a review that
may reorder or cut what follows. The longer-term direction is in [docs/VISION.md](docs/VISION.md); this file holds
the scheduled part.

## V0: execution model and first providers (target 0.1.0)

| Milestone | Goal | Key exit criteria | Estimate |
|---|---|---|---|
| **M0** | Executable vertical slice of the execution model, offline only | See M0_PLAN.md. Done; see docs/M0_RETROSPECTIVE.md | 4 weeks (took longer) |
| **M1** | Real providers and the open investigations | See M1_PLAN.md: SPI gaps closed first; an OpenAI-compatible adapter passing a shared conformance suite on fixtures; `HttpPort` with http4s Ember; cancelling a run closes the HTTP connection (test server); ADR-0011 and ADR-0012 decided | 4 to 5 weeks |
| **M2** | Structured output and schemas | Typed final output `Agent[O]` with decode retry; schemas from the module chosen in ADR-0011 pass both providers' validation | 2 weeks |
| **M3** | Second provider and adapter modules | Native Anthropic adapter, or a verified sttp-ai adapter; provider options (ADR-0009) for prompt caching and reasoning settings | 2 to 3 weeks |
| **M4** | Release 0.1.0 | Docs site with compiled examples; `sig-testkit` published; MiMa baseline; nightly live smoke tests with a spend cap | 2 weeks |

Not in V0: embeddings, retrieval, MCP, OpenTelemetry, persistence, multi-agent composition.

**Model independence.** The target is that developers use the model they prefer: OpenAI, Anthropic, Google
Gemini, DeepSeek, Mistral, Ollama and local models, OpenAI-compatible endpoints and custom models. Only the
first two adapters are scheduled: OpenAI-compatible (M1), which also reaches DeepSeek, Ollama and other
compatible servers, and native Anthropic (M3); the rest follow demand. docs/MODEL_INTEGRATION.md lists the SPI
gaps to close first; the highest-impact ones, to decide in M1 with an ADR:

- opaque, provider-tagged state on assistant turns (reasoning and thought signatures), journalled for replay;
- a stop reason on completion (output cap, content filter, refusal);
- error categories and retry-after hints, with backoff between retries;
- typed per-call options and runtime capabilities (ADR-0009);
- usage beyond input and output tokens (cached, reasoning);
- multimodal message content (after M1).

## V1: production runtime (hypothesis)

- OpenTelemetry via otel4s, mapping run events to GenAI semantic-convention spans.
- Journal persistence (Postgres), with format versioning and redaction hooks first.
- Approval workflows that survive a process restart (requires the persisted journal).
- Continuation API: start a run from a provider-compatible projection of a finished run, with reconciliation of
  unresolved side effects first (ADR-0017).
- Conversation store port.
- Evaluation: replay-based regression suites and an assertion DSL. LLM-as-judge suites stay out of scope.
- MCP client tools, if user demand confirms it.

## V2: durable and distributed (hypothesis)

- Durable execution: resume a run from its persisted journal after a crash.
- Composition: sub-agents and handoffs as composed state machines.
- Retrieval integrations through existing store clients.
- Optional Pekko integration (ADR-0014): host the machine in a persistent or sharded entity.
- Distributed orchestration only with user evidence that single-node durability is insufficient.

## Decisions pending outside the milestones

- [x] Project name: SIG, Scala Intelligence Gateway (decided 2026-12-22). No exact conflict found; "SIG" is a
  common acronym, outr/sigil is a similarly named Scala agent library, and "AI gateway" is an established
  product category (proxies), which the positioning must distinguish SIG from.
- [ ] Maven group id and domain (currently the placeholder `io.github.sigruntime`).
- [ ] Contribute to sttp-ai instead of a new library? Talk to its maintainers before M1.
- [ ] Five design-partner teams to validate scope before M1.
- [ ] Scala 3.3 LTS versus latest Scala 3 as the compile target (ADR-0001 proposes LTS).
