# ADR-0018: Tool execution lifecycle, run-level slots and runtime-level permits

Status: Proposed (increment 8)

## What
- A started tool execution has its own lifecycle, separate from the run's outcome and from the model's view:
  `Running → CancelRequested(reason) → Abandoned(reason) → Terminated(outcome)`, with `Running → Terminated`
  and `CancelRequested → Terminated` as the short paths. The run's state keeps one `Execution` per accepted
  start (`RunState.executions`); statuses only move forward.
- **Three facts are kept apart:** cancellation *requested* (Sig asked, the operation may continue),
  cancellation *completed* (the body terminated: `Terminated`), and execution *abandoned* (Sig stopped
  waiting, the body has not terminated).
- **Two limits, two owners.** The run-level slot (`Budget.maxConcurrentTools`) is in the machine: an abandoned
  execution occupies its slot until it terminates, so later calls in the same run queue behind it. The
  runtime-level permit (`RuntimeConfig.maxToolBodies`, default 64) is a semaphore shared by all runs: taken
  before the start request, released by the body's own finalizer, so abandoned bodies of finished runs still
  count, and cannot accumulate past the limit.
- The run's terminal outcome is immutable. After the finish the machine only records: an abandonment, a
  termination (a `LateSettlement` if the outcome is known and was reported unknown). No command, no event, no
  restart. `RunHandle.result` completes at the finish; `RunHandle.settled` when no execution is left running.

## Why
- "The run ended" and "every operation ended" are different facts; conflating them either hangs the run or
  hides live side effects.
- Freeing a slot or permit at abandonment would let a tool that ignores cancellation be started again and
  again, each copy still running.
- A fiber cannot be moved between supervisors, so bodies start in the runtime's tool supervisor from the
  first instant; the run never owns them.

## How
- Observations `ToolTimedOut`, `ToolAbandoned` and `ToolFinished` (in any order the protocol allows) drive the
  lifecycle; `ToolFinished` for an abandoned execution frees the slot and fills it from the queue.
- The permit is held exactly while a body may be running: released by the launcher if the start is refused or
  interrupted before the body exists, otherwise by `guaranteeCase` on the body.
- A keeper fiber in the runtime's keeper supervisor records late terminations once the run's own fibers are
  gone; if shutdown stops it first, a settlement registered with the runtime completes `settled` with what
  has terminated. Shutdown order: tool bodies, keepers, pending settlements.

## Why not
- **A semaphore per run only:** abandoned bodies of finished runs would be invisible to new runs.
- **A runtime semaphore only:** the run's own concurrency bound would stop being a property of its commands,
  and replay could not reproduce which calls ran when.
- **Recording late terminations as new run events:** the run's event stream is closed at the finish
  (ADR-0016); the record is the journal and the final state.

## Trade-off
A run whose earlier body was abandoned may stall on the slot it holds, up to the run's own deadline. A runtime
can be starved by abandoned bodies; `activeToolBodies` makes that visible.

## Revisit when
Distributed execution (ADR-0014) needs permits shared across processes.
