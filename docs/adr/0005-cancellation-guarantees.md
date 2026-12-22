# ADR-0005: Layered cancellation and timeout guarantees

Status: Proposed (revised 2026-12-20 after M0 review; revised 2026-12-22 with increment 8)

## What
Sig guarantees what it controls and makes the rest explicit. **Neither cancellation nor a timeout can forcibly
stop an uncancelable, blocking or non-cooperative tool, and runtime shutdown is not bounded.**

- Guaranteed: after a cancel or deadline observation the machine issues no new work, and no tool body starts;
  Sig-owned resources are finalized; every running cooperative tool body is asked to stop; Sig stops waiting
  for it after `cancelGrace` (default 5 s) and `result` completes.
- A per-tool timeout means "Sig asks the tool to stop, and stops waiting after the grace period", not "the tool
  stops". The outcome is `Unknown(TimedOut)` unless the body finished anyway.
- A body that does not stop within the grace period is **abandoned**: the model is told `Unknown(Abandoned)`,
  but the body stays owned by the runtime, keeps its concurrency slot and runtime permit, and its eventual
  termination is recorded (as a late settlement if its outcome is known). Abandonment is a statement about Sig
  waiting, never about the operation.
- Each tool declares `CancellationMode.Cooperative` (default) or `Uninterruptible`. An uninterruptible tool is
  never sent a cancellation and is always waited for, without a bound; it cannot have a timeout (`Agent.of`
  rejects one).

## Non-guarantees (stated, tested where testable)
- Sig cannot interrupt `IO.blocking`, `uncancelable` regions, native calls or busy loops. `IO.interruptible`
  is interrupted, if the code underneath honours thread interruption.
- A finished run (`result`) does not mean every operation it started has finished. `settled` means that, and
  it can take arbitrarily long.
- Runtime shutdown cancels every body and waits for each one to terminate: a body that never terminates makes
  shutdown never return.
- A cancelled tool may still have had its effect: `Unknown` outcomes are never retried (ADR-0015).

## Why
- On the JVM, `IO.blocking` and uncancelable regions cannot be interrupted; Cats Effect `cancel` and `timeout`
  both wait for them, and `race(fiber.cancel, timer)` does not stop waiting either (CatsEffectSemanticsSuite).
  Promising otherwise would be false.
- Some operations must not be torn mid-way; the tool author should be able to say so.
- Callers need to know when a side effect might still happen after a run ended.

## How
- Never call `timeout` or `cancel` on a tool fiber and wait: start `fiber.cancel` in its own fiber in the
  runtime's tool supervisor, and race the body's own termination signal against a timer.
- The execution lifecycle (ADR-0018) is in the pure machine: `Running → CancelRequested → Abandoned →
  Terminated`, each transition an observation, so replay reproduces it.
- Tests under `TestControl` (CancellationSuite, ParallelToolsSuite): cooperative stop and finalization;
  cancel during approval and during streaming; grace expiry and late settlement; uninterruptible waiting;
  permit accounting; shutdown with active and abandoned bodies; a full event channel; no start after the
  terminal decision.

## Why not
- **Always await tools:** a hung tool would hang cancellation forever.
- **Abandon immediately:** loses prompt cleanup for cooperative tools, the common case.
- **Free the slot on abandonment:** lets abandoned work pile up beyond every configured bound (ADR-0018).
- **Thread interruption by default (`IO.interruptible`):** unsafe for code not written for it; left to the tool.
- **A bounded shutdown that walks away from fibers:** a fiber cannot be detached from its supervisor, and
  leaking it silently would hide running side effects.

## Trade-off
A tool can complete after the run reports its outcome, and shutdown can hang on a tool that never stops. Both
are recorded or documented, not hidden.

## Revisit when
Durable execution (V2) needs compensation for unknown side effects, or a supervisor with bounded release
becomes available.
