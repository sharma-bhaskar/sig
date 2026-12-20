# ADR-0005: Layered cancellation and timeout guarantees

Status: Proposed (revised 2026-12-20 after M0 review)

## What
Sig guarantees what it controls and makes the rest explicit. **Neither cancellation nor a timeout can forcibly
stop an uncancelable or non-cooperative tool.**

- Guaranteed: after a cancel or deadline observation the machine issues no new work; Sig-owned resources are
  finalized; every in-flight tool fiber receives cancellation; Sig stops waiting for a cooperative tool after
  `cancelGrace` (default 5 s) and the run finishes.
- A per-tool timeout means "Sig stops waiting", not "the tool stops". The result is `Unknown(TimedOut)`.
- A tool that does not stop within `cancelGrace` is `Unknown(Abandoned)`. Its fiber stays owned by the runtime
  supervisor; if it later finishes, the outcome is recorded as a late settlement.
- Each tool declares `CancellationMode.Cooperative` (default) or `Uninterruptible`. An uninterruptible tool is not
  started after cancellation is requested and is awaited if already running.

## Why
- On the JVM, `IO.blocking` and uncancelable regions cannot be interrupted; Cats Effect `cancel` and `timeout`
  both wait for them. Promising otherwise would be false.
- Some operations must not be torn mid-way; the tool author should be able to say so.
- Callers need to know when a side effect might still happen after a run ended.

## How
- Never call `timeout` or `cancel` directly on a tool fiber from the run's own fiber: race `fiber.join` against a
  timer, and start `fiber.cancel` in the runtime supervisor, waiting on it with a bound.
- Unknown outcomes are handled by ADR-0015.
- Tests under `TestControl`: a cooperative tool stops; an uncancelable tool is abandoned after grace and settles
  later; an uninterruptible tool is awaited; a per-tool timeout returns `Unknown(TimedOut)` while the body keeps
  running; finalizers run in every case.

## Why not
- **Always await tools:** a hung tool would hang cancellation forever.
- **Abandon immediately:** loses prompt cleanup for cooperative tools, the common case.
- **Thread interruption by default (`IO.interruptible`):** unsafe for code not written for it; offered as an
  opt-in helper.

## Trade-off
A tool can complete after the run reports its outcome. This is recorded, not hidden.

## Revisit when
Durable execution (V2) needs compensation for unknown side effects.
