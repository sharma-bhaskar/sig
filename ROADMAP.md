# Sig roadmap

Status: draft, 2026-12-20. A hypothesis, not a commitment. Each milestone ends with a review that may reorder
or cut what follows. Durations are estimates for two engineers and will be revised after M0.

## V0: execution model and first providers (target 0.1.0)

| Milestone | Goal | Key exit criteria | Estimate |
|---|---|---|---|
| **M0** | Executable vertical slice of the execution model, offline only | See M0_PLAN.md | 4 weeks |
| **M1** | Real providers and the open investigations | ADR-0011 and ADR-0012 decided; one first-party adapter (Anthropic or OpenAI) passing a shared conformance suite on recorded fixtures; `HttpPort` with http4s Ember; cancelling a run closes the HTTP connection (test server) | 3 to 4 weeks |
| **M2** | Structured output and schemas | Typed final output `Agent[O]` with decode retry; schemas from the module chosen in ADR-0011 pass both providers' validation | 2 weeks |
| **M3** | Second provider and adapter modules | Second first-party adapter or a verified sttp-ai adapter; provider options (ADR-0009) for prompt caching and reasoning settings | 2 to 3 weeks |
| **M4** | Release 0.1.0 | Docs site with compiled examples; `sig-testkit` published; MiMa baseline; nightly live smoke tests with a spend cap | 2 weeks |

Not in V0: embeddings, retrieval, MCP, OpenTelemetry, persistence, multi-agent composition.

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

- [ ] Final project name, group id and domain (the working name "Sig" collides with outr/sigil).
- [ ] Contribute to sttp-ai instead of a new library? Talk to its maintainers before M1.
- [ ] Five design-partner teams to validate scope before M1.
- [ ] Scala 3.3 LTS versus latest Scala 3 as the compile target (ADR-0001 proposes LTS).
