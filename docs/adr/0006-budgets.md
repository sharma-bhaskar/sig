# ADR-0006: Estimates, observed usage and enforceable limits

Status: Accepted (revised 2026-12-20: retries count against the model-call budget; implemented in increment 3)

## What
Three distinct quantities: **estimates** (before a call, approximate), **observed usage** (reported by the
provider after a call, possibly missing), and **enforceable limits** (the user's `Budget`). Each limit
documents what it can actually guarantee:

| Limit | Guarantee |
|---|---|
| `maxModelCalls` | Exact: enforced by the pure machine. Every model invocation counts, including retries |
| `maxToolCalls` | Exact: enforced by the pure machine, all or nothing per batch. 0 is valid and forbids tool execution |
| `maxConcurrentTools` | Exact: semaphore |
| `deadline` | Bounded by cancellation latency (ADR-0005) |
| `maxOutputTokensPerCall` | Enforced by the provider via its max-tokens parameter |
| `maxTotalTokens` | Best effort: refuse a call unless counted + input estimate leaves room for one output token; cap the call's output at the remaining room; overshoot bounded by the error of the input estimate, and visible in the ledger |
| Cost | Reporting only |

## Why
- Calling a token limit "enforced" when it can be exceeded by one large input misleads users about cost risk.
- Cancelled streams often have no usage; the ledger must say when a number is an estimate.

## How
- Ledger entries are `Observed(usage)` (reported by the provider) or `Estimated(usage)` (Sig's estimate, when the
  provider reported nothing: a failed or aborted call, or a provider that omits usage). There is no
  "unreported" entry: a missing report is replaced by an estimate so it still counts against the budget, but it
  stays marked as an estimate.
- Before each `CallModel` the machine checks, in order: `modelCalls < maxModelCalls`, then
  `tokensCounted + estimate(request) < maxTotalTokens`. The command carries `maxOutputTokens`: the per-call limit,
  lowered to the remaining room. The provider must apply it.
- Every model invocation counts, including retries and replies rejected for ambiguous call ids.
- Before a tool batch, the machine checks that the calls that would run fit in what remains of `maxToolCalls`. If
  not, **none** runs and the run stops: the model planned the batch as a whole, and running part of it leaves
  effects the model never sees. Calls answered without running (unknown tool) need no budget.
- Exhaustion is the normal outcome `Stopped(BudgetExhausted(limit))`, with nothing in flight to abort.
- Estimates are computed inside the pure machine by `TokenEstimate` (about four characters per token, plus a
  per-message overhead). It is deterministic and model-independent, so it is part of replay: changing it changes
  replayed traces. Provider token-counting APIs may refine estimates later, passed in as observations.

## Why not
- **A single "token budget" number:** hides the difference between what Sig can stop and what it can only
  observe.
- **Exact tokenizers in core:** model-specific, large, and still approximate for some providers.

## Trade-off
The budget API is more verbose and needs clear documentation.

## Revisit when
Providers offer server-side hard spend limits per request; then map `maxTotalTokens` to them where available.
