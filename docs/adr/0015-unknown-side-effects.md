# ADR-0015: Unknown outcomes of side-effecting operations are explicit and never repeated automatically

Status: Proposed (added 2026-12-20 after M0 review; implemented in increment 2)

## What
A tool outcome is `Succeeded`, `Failed` or `Unknown(reason)`. `Unknown` means Sig stopped waiting before the tool
body returned (timed out, abandoned, cancelled in flight) and cannot say whether the side effect happened.

- For a **side-effecting** tool, `Unknown` stops the run with `Stopped(UnknownSideEffect(call))`, and any other
  in-flight work is aborted.
- For a **read-only** tool, the model receives a result saying the outcome is unknown, and the run continues.
- The machine never issues a second `ExecuteTool` for the same call id, and never retries a tool on its own.
- Runs that finish with work still in flight list it as `unresolved`. A late `ToolFinished` after the run finished
  is recorded in `settledAfterFinish`.

## Why
- Retrying a payment whose first attempt timed out is how duplicate charges happen. The safe default is to stop
  and tell a human or the caller.
- Read-only tools can be retried by the model if it chooses; nothing external changes.

## How
- `ToolSpec.effect` is `ReadOnly` or `SideEffecting`, set by the tool constructor (ADR-0013).
- Model calls are not treated as external side effects: a failed model call may be retried under the retry policy,
  and each retry counts against `maxModelCalls` (ADR-0006).

## Why not
- **Let the model decide after an unknown write:** the model cannot know either, and may simply call again.
- **Idempotency keys handled by Sig:** valuable later, but they depend on the tool's backend supporting them.

## Trade-off
A run stops on an unknown write even when the write probably succeeded. A future `onUnknown = ReportToModel`
option per tool can relax this for idempotent operations.

## Revisit when
Tools can declare idempotency keys, or durable execution adds compensation.
