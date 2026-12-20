# ADR-0006: Estimates, observed usage and enforceable limits

Status: Proposed (revised 2026-12-20: retries count against the model-call budget)

## What
Three distinct quantities: **estimates** (before a call, approximate), **observed usage** (reported by the
provider after a call, possibly missing), and **enforceable limits** (the user's `Budget`). Each limit
documents what it can actually guarantee:

| Limit | Guarantee |
|---|---|
| `maxModelCalls` | Exact: enforced by the pure machine. Every model invocation counts, including retries |
| `maxToolCalls` | Exact: enforced by the pure machine |
| `maxConcurrentTools` | Exact: semaphore |
| `deadline` | Bounded by cancellation latency (ADR-0005) |
| `maxOutputTokensPerCall` | Enforced by the provider via its max-tokens parameter |
| `maxTotalTokens` | Best effort: refuse a call when observed + estimate exceeds the limit; cap each call at the remainder; overshoot bounded by one call's estimate error and reported |
| Cost | Reporting only |

## Why
- Calling a token limit "enforced" when it can be exceeded by one large input misleads users about cost risk.
- Cancelled streams often have no usage; the ledger must say when a number is an estimate.

## How
- `UsageLedger` entries carry `Observed(usage)`, `Estimated(usage)` or `Unreported` (a cancelled stream with no estimate yet).
- `maxModelCalls` replaces the earlier `maxSteps`: a step with two retries uses three model calls, because each costs tokens and time.
- The machine receives estimates inside observations, keeping it pure. M0 uses a simple characters-per-token
  heuristic; provider counting APIs come with real adapters.
- `StopReason.BudgetExhausted(limit, ledger)` reports which limit stopped the run.

## Why not
- **A single "token budget" number:** hides the difference between what Sig can stop and what it can only
  observe.
- **Exact tokenizers in core:** model-specific, large, and still approximate for some providers.

## Trade-off
The budget API is more verbose and needs clear documentation.

## Revisit when
Providers offer server-side hard spend limits per request; then map `maxTotalTokens` to them where available.
