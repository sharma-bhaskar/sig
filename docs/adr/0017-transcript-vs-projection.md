# ADR-0017: The execution transcript is a record; continuation uses a separate projection

Status: Accepted (2026-12-20). The projection and the continuation API are deferred beyond M0.

## What
Sig keeps two representations of a conversation:

1. **The execution transcript** (`RunState.transcript`, together with the ledger, unknown outcomes, late
   settlements and approval records): an immutable record of what actually happened. It may end with tool calls
   that have no result, when a run stopped mid-batch (cancel, deadline, budget, denial with halt, unknown
   outcome). Sig never edits it after the fact.
2. **A provider-compatible conversation projection** (future): a view derived from the record that a provider will
   accept as the start of a new run, where every tool call has a matching result.

## Rules for the projection
- It is derived, never stored back into the record. The record stays the source of truth for audit and replay.
- It never fabricates a successful result. A call that did not run is projected as "not executed" with the
  reason (cancelled, budget, denied); a read-only call with an unknown outcome as "outcome unknown"; a late
  settlement may be projected with its real outcome, marked as late.
- **Unresolved side effects block continuation** until they are reconciled. A side-effecting call whose outcome is
  unknown (`RunState.unresolvedSideEffects`) is not projected until the caller states what happened: confirmed
  applied (with a result), confirmed not applied, or checked by a reconciliation tool. Reconciliation is itself
  recorded, not written into the old transcript.

## Why
- An audit record that is rewritten for a provider's convenience can no longer be trusted.
- A fabricated "success" or a guessed "failure" for an unknown payment invites the model to repeat it or to tell
  the user something false.
- Separating the two lets the projection rules change per provider without touching recorded history.

## Why not
- **Append synthetic results to the transcript when a run stops:** changes the record and hides uncertainty.
- **Drop unanswered calls from the transcript:** loses the fact that the model asked for them.

## Consequences for M0
Nothing is implemented beyond the record. The continuation API (start a run from a finished run's projection)
is deferred to a later milestone, after journal persistence.

## Revisit when
The continuation API is designed, or durable execution needs to resume runs.
