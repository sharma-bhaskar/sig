# ADR-0004: Resource ownership and lifecycle

Status: Proposed (revised 2026-12-20 after M0 review)

## What
Every resource has exactly one owner, and every owner is a `Resource` or an FS2 scope:

- `SigRuntime` (application lifetime) owns the HTTP client pool (M1+) and a `Supervisor` in which **every tool
  fiber is started**.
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
- Each tool runs as `runtimeSupervisor.supervise(tool)`; the run keeps the `Fiber` and, on finish or abort, starts
  `fiber.cancel` in the runtime supervisor and waits for it up to `cancelGrace`.
- The event channel is bounded (default 256). Producers backpressure; termination never waits for channel
  space (ADR-0016).
- Increment 8 starts with focused tests of the Cats Effect behaviour this relies on: supervisor release cancels
  children and waits; `cancel` and `timeout` wait for uncancelable regions; a fiber started in a long-lived
  supervisor survives the release of the scope that holds its handle.

## Why not
- **Tools in a run-scoped supervisor, "handed over" on abandonment:** not possible; supervisors cannot adopt
  fibers.
- **Plain `start` without a supervisor:** an abandoned fiber would be unowned and invisible at shutdown.
- **Unbounded event queue:** a slow consumer would grow memory without limit.

## Trade-off
Runtime shutdown waits for tools stuck in uncancelable regions. That can delay application shutdown; the
runtime will log which tools it is waiting for.

## Revisit when
Users need to detach a run from any consumer (fire and poll). That implies a runtime-owned or durable run
(V1/V2).
