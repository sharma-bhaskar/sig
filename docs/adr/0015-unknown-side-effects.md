# ADR-0015: Unknown outcomes are explicit, never repeated automatically, and accounted separately

Status: Accepted for M0 (revised 2026-12-20 after the increment 0–2 review)

## What
A tool outcome is `Succeeded`, `Failed` or `Unknown(reason)`.

- `Failed` means a **known** failure with no effect applied: the tool declared it, or its arguments failed to
  decode so the body never ran.
- `Unknown` means Sig cannot say whether the effect happened: the tool timed out, was abandoned, was aborted in
  flight when the run finished, or (for side-effecting tools) raised an unexpected error part-way through
  (`FailedDuringExecution`). Uncertainty is preserved: Sig never downgrades it to `Failed`.

What the run does with an unknown outcome is the tool's `onUnknown` policy:

| Tool | Default | Configurable |
|---|---|---|
| Read-only | `ReportToModel`: the model receives a structured `OutcomeUnknown(reason)` result and the run continues | Yes: `Halt` |
| Side-effecting | `Halt`: the run stops with `Stopped(UnknownToolOutcome)` and the rest of the batch is aborted | No: `AgentSpec.of` rejects anything else |

When the run finishes (cancel, deadline, failure) with tools in flight, every aborted tool is recorded as
`Unknown(AbortedInFlight)`. `RunState.unresolvedSideEffects` lists side-effecting tools whose outcome is still
unknown: the effects a caller must check.

## Terminal outcome versus settlement accounting
The terminal outcome is decided once and is immutable. A tool's real outcome may arrive later (a late
settlement). It is recorded in `RunState.lateSettlements` and appears in the journal as an observation, but it:

- never resumes the run or produces commands;
- never reaches the model (in M0, even for read-only tools);
- never changes the terminal outcome, the transcript, the counters or the ledger.

While the run is active, a termination of an abandoned execution emits `ToolTerminated` for observers; after
the finish, no events. The execution's own lifecycle (requested, abandoned, terminated) is kept apart from
these settlements (ADR-0018).

## What "never executed twice" does and does not mean
The machine guarantees that **no call id is sent for execution more than once per run**: a reply that is
ambiguous (empty id, an id repeated in the reply, or an id already used in the conversation) is rejected whole,
before any tool command, and counts as a failed attempt.

This is **not** exactly-once external execution. Duplicates can still happen outside the machine's control:

- the model can request the same operation again under a new call id;
- the tool's own client may retry a request internally, or the network may deliver it twice;
- after a crash, a future durable executor that resumes a run must not re-issue in-flight side effects, which
  needs idempotency support from the tool.

Idempotency keys are the usual mitigation, and they are a downstream guarantee, not Sig's. Sig will be able to
supply a stable key per command (run id plus command id); using it is the tool's responsibility. What a key buys
depends on the downstream system:

- **implementation:** whether it deduplicates at all, and atomically with applying the effect;
- **scope:** what the key is unique within (an account, an endpoint, an API version), and whether a retry with
  different arguments under the same key is rejected or silently treated as new;
- **retention:** how long keys are remembered. A retry after the retention window is a new operation.

So the strongest honest claim is: Sig issues each call id at most once per run; with idempotency keys, duplicate
deliveries are deduplicated to the extent the downstream system's implementation, key scope and retention allow.

## Why
- Retrying a payment whose first attempt timed out is how duplicate charges happen. Stopping is the safe default.
- Read-only tools change nothing, so the model can reasonably proceed with an "unknown" result.
- Keeping the outcome immutable makes runs auditable: what was decided is what happened.

## Why not
- **Let the model decide after an unknown write:** the model cannot know either, and may simply call again.
- **Inject late read-only results into the conversation:** changes the transcript after the fact and complicates
  replay; possible later as an explicit feature.
- **Treat any tool exception as `Failed`:** loses the uncertainty for side effects.

## Revisit when
Tools can declare idempotency keys, or durable execution adds compensation.
