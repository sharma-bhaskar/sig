# ADR-0007: Deterministic replay from an observation journal

Status: Proposed (revised 2026-12-20: observed ordering and unknown outcomes; revised 2026-12-22: implemented in increment 9)

## What
A journal is the ordered list of observations of a run, each with a sequence number, a recorded timestamp and
the `CommandId` it answers, plus a header (machine version, agent-definition hash). Replay feeds it to the same
machine through a `ReplayInterpreter` that performs no effects.

Replay succeeds when every issued command matches the one the next observation answers and the resulting
events and outcome equal the recorded ones. Otherwise it fails with `ReplayDivergence(seq, expected, actual)`.

## Why
- Offline regression tests for agents without API costs or flakiness.
- Debugging production runs from their journals.
- Foundation for durable resume (V2), which needs exactly the same journal.

## How
- Recorded: model responses (with delta chunks and usage), tool results (success, failure, abandoned), approval
  decisions, deadline and cancel signals, clock readings, generated ids.
- Not performed in replay: model calls, tool bodies, approvals, real clock, random ids. A test gives replay tools
  whose bodies fail, to prove they are never invoked.
- One sequencer assigns every observation its sequence number before the machine sees it. The journal therefore
  preserves the observed order of each streaming chunk (chunks are separate observations), parallel tool
  completions, and cancel and deadline signals relative to everything else.
- Unknown tool outcomes are replayed as unknown. Replay never re-executes a side effect to resolve one (ADR-0015).
- M0 keeps journals in memory and round-trips them through Circe JSON. No persistence.

## As implemented (increment 9)
- The journal is `Journal(header, entries)` in `sig-core`. The header holds only the format version. Each entry
  holds the observation and the SHA-256 digests of the commands the machine issued in response, so replay
  compares commands without storing them (a `CallModel` carries the whole conversation).
- Replay is a pure function, `Replay.run(spec, journal)`, not an interpreter: with no effects reachable, the
  "no model, tool, approval or clock during replay" guarantee holds by construction.
- No agent-definition hash in the header: divergence is detected by the commands themselves, at the first entry
  they differ, which is more precise than refusing any changed agent up front. A changed agent whose commands
  do not change replays successfully.
- The command id each observation answers is inside the observation; it is not stored separately.

## Why not
- **Record HTTP traffic (VCR-style):** replays at the wrong layer; tool side effects and timing are not covered.
- **Record events instead of observations:** events are derived; replaying them re-triggers nothing useful and
  cannot detect divergence.
- **Seeded randomness instead of recording:** does not capture model or tool non-determinism.

## Trade-off
Journals contain prompts and tool outputs; they are sensitive data. Journal format changes need versioning once
persisted.

## Revisit when
Persistence arrives (V1/V2): add schema versioning and redaction before any store module ships.
