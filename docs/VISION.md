# SIG vision

Status: draft, 2026-12-22, written after M0. A direction, not a commitment: each phase is reviewed before the
next starts, and the ROADMAP holds the scheduled part.

## The idea

Most "AI gateways" govern model traffic: routing, API keys, rate limits. Few govern what agents do: which
tools they call, with which arguments, who approved it, what it cost, and what happened when it failed.

**SIG aims to be the gateway for agent actions.** Every action an agent takes passes through SIG, which
applies policy, asks for approval where required, enforces budgets, records everything, and can replay it.

> Run AI agents in production the way you run payments: every action authorized, bounded, recorded and
> replayable.

M0 built the foundation this needs: a pure, replayable state machine; exact-call approvals; budgets; honest
cancellation; unknown outcomes that are never retried; verified replay.

## Two products, one engine

1. **SIG library**, embedded in Scala (and later Java) services. What exists today.
2. **SIG server**, a standalone runtime that any language talks to over an API: start runs, stream their
   events, cancel them, answer approvals, fetch journals. Durable runs, multi-tenancy, quotas, and agents defined
   as configuration as well as code.

The server is what makes SIG usable by teams that do not write Scala. It comes after the library is usable
with real models.

## What "real system" means: the pillars

| Pillar | Target | Today |
|---|---|---|
| Models | OpenAI-compatible adapter first (OpenAI, DeepSeek, Ollama, vLLM, gateways), then native Anthropic and Gemini | Scripted model only |
| Tools | Typed Scala tools, HTTP tools, MCP servers | Typed tools |
| Policy | Rules over arguments ("refund at most $50"), rate limits, time windows, per-tenant rules, separation of duties | Auto, approve, deny, per tool |
| Security | Untrusted content tracked through a run (tool outputs, documents), secrets never shown to models, audit log | Not started |
| Durability | Persisted journal, resume after a crash, approvals that wait hours | Journal and replay in memory |
| Observability | OpenTelemetry traces; cost per run, agent and tenant | Events only |
| Quality | Production journals as regression tests: replay last week's runs against a changed agent | Replay with divergence |
| Context | Trimming and summarizing long conversations; memory across runs | Not started |
| Composition | Skills (reusable bundles of instructions, tools and policies), sub-agents, handoffs | Not started |
| Triggers | Schedules, webhooks, queues | Not started |
| Interfaces | Java API, CLI, web UI (runs, approvals, replay viewer) | Scala API |

## What should set SIG apart

1. **Every action authorized**: exact-call approval and a policy engine, not just "human in the loop".
2. **Verified replay**: journals that show what happened and catch behaviour changes before deploy.
3. **Honest guarantees**: documented limits on cancellation, unknown outcomes never retried, budgets enforced
   by a pure machine.
4. **Typed end to end**: mistakes caught at compile time where others find them at run time.
5. **Governance built in**: audit, spending caps and tenancy without a separate gateway product.

## Limits we will keep stating

- SIG cannot forcibly stop blocking or uncancelable code, and shutdown is not bounded (ADR-0005).
- Prompt-injection defences reduce risk; they do not remove it. Claims will say what is and is not covered.
- Model support means "an adapter exists and passes the conformance suite", never "works with every model".

## Phases

| Phase | Goal | Contents | Milestones |
|---|---|---|---|
| 1. Usable library | Developers build real agents with real models | HTTP port, OpenAI-compatible adapter, SPI gaps, schema derivation, skills, Maven Central | M1 to M4 (V0, 0.1.0) |
| 2. Trusted runtime | Safe in production | Policy engine, untrusted-content tracking, OpenTelemetry and cost, persisted journal and resume, MCP tools | V1 |
| 3. SIG server | Usable from any language | Run and approval API, tenancy and quotas, agents as configuration, triggers, CLI | V2 |
| 4. Platform | Wider reach | Web UI, chat-app approvals, evaluation suites, Java API, more providers | Later |

## Risks

- **Scope.** This is far larger than V0. Each phase must be usable on its own; nothing starts before the
  previous phase's review.
- **A small Scala audience.** The Java API and the server widen it.
- **No users yet.** Design partners (issue #32) should shape the policy engine and the server API.
