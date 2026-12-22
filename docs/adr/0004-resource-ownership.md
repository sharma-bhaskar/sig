# ADR-0004: Resource ownership and lifecycle

Status: Proposed (revised 2026-12-20 after M0 review; revised 2026-12-22 with increment 8)

## What
Every resource has exactly one owner, and every owner is a `Resource` or an FS2 scope:

- `SigRuntime` (application lifetime) owns the HTTP client pool (M1+), a tool `Supervisor` in which **every tool
  body is started**, a keeper `Supervisor` for runs that finished with abandoned bodies, and the runtime-wide
  body permits (ADR-0018).
- A `RunHandle` resource owns one run: the sequencer, the deadline timer, the model-stream fiber and the bounded
  event channel. It holds tool fibers only as handles.
- `run` (a stream) is a convenience over `start` (a handle): closing the stream releases the handle and cancels the
  run.

## Why
- Agents spawn concurrent work (parallel tools, streaming responses, timers). Without a single owner, leaks are
  likely on cancel and error paths.
- A Cats Effect fiber belongs to the supervisor that started it and cannot be transferred. If tools started in a
  run-scoped supervisor, closing the run would block on any uncancelable tool, and the run could not finish within
  `cancelGrace`. Starting tools in the longer-lived runtime supervisor lets the run stop waiting while the fiber
  stays owned and accounted for.

## How
- Each tool body runs as `toolSupervisor.supervise(body)`, wrapped so that its own finalizer records its
  termination and releases its permit; the run keeps the `Fiber` and, on a timeout or the finish, starts
  `fiber.cancel` in the tool supervisor and waits for the termination signal up to `cancelGrace`.
- A run that finishes with abandoned bodies hands its final record to a keeper fiber in the keeper supervisor,
  which records their terminations and completes `RunHandle.settled`.
- Shutdown releases, in order: tool bodies (cancelled, each waited for), keepers, then any settlement a keeper
  had not completed.
- The event channel is bounded (default 256). Producers backpressure; termination never waits for channel
  space (ADR-0016).
- The Cats Effect behaviour this relies on is pinned by `CatsEffectSemanticsSuite`: supervisor release cancels
  children and waits; `cancel` (even raced against a timer) waits for uncancelable regions; a fiber started in
  a long-lived supervisor survives the fiber that started it; a fiber cancelled before it starts runs no
  finalizer; `IO.blocking` is not interrupted and `IO.interruptible` is.

## Why not
- **Tools in a run-scoped supervisor, "handed over" on abandonment:** not possible; supervisors cannot adopt
  fibers.
- **Plain `start` without a supervisor:** an abandoned fiber would be unowned and invisible at shutdown.
- **Unbounded event queue:** a slow consumer would grow memory without limit.

## Trade-off
Runtime shutdown waits for tools stuck in uncancelable regions, without a bound. That can delay application
shutdown indefinitely; `SigRuntime.activeToolBodies` shows how many bodies are still alive. Naming them in
logs waits for the observability work (M1).

## Revisit when
Users need to detach a run from any consumer (fire and poll). That implies a runtime-owned or durable run
(V1/V2).
