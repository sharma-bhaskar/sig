# ADR-0016: Run termination is independent of event delivery

Status: Proposed (added 2026-12-20 after M0 review; implemented from increment 6)

## What
- The machine decides the outcome; the interpreter records it in the journal and completes the run handle's
  `result`. Delivering `RunEvent`s to a consumer is best effort.
- A consumer that disconnects cannot receive the cancellation event its disconnect caused; the outcome
  `Cancelled(ConsumerGone)` is still recorded.
- Cancellation, deadline enforcement and finalization never wait for space in the event channel.

## Why
- Treating the event stream as the source of truth makes the outcome depend on a consumer's behaviour.
- A bounded channel plus a slow or absent consumer is a deadlock if termination needs to publish.

## How
- Cancel and deadline signals use a control `Deferred` raced against the sequencer's input queue.
- Publishing is raced against the control signal; finalizers do not publish.
- `RunHandle.result` is a `Deferred` completed on every exit path, including errors and cancellation.
- Tests: a consumer that never pulls plus a deadline still finishes within deadline + `cancelGrace` and
  completes `result`; a consumer that takes 3 events cancels the run and `result` reports `ConsumerGone`.

## Why not
- **Guaranteed delivery of the terminal event:** impossible when the consumer is gone.
- **Unbounded channel to avoid blocking:** trades a deadlock for unbounded memory.

## Trade-off
Two ways to learn the outcome (the event and `result`). Documentation says `result` is authoritative.

## Revisit when
Persistent runs (V1/V2) let a consumer reconnect and read missed events from the journal.
