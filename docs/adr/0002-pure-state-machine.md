# ADR-0002: Agent execution as a pure state machine with a separate interpreter

Status: Proposed

## What
An agent run is a state machine. A pure, total function `transition(state, observation)` returns the next
state, the commands to perform and the events to publish. A separate effectful interpreter performs commands
and feeds their results back as observations.

## Why
- **Testability.** Budget and policy rules are checked by property tests over a pure function, without fibers,
  clocks or mocks.
- **Replay and durability.** If the only non-determinism is the observation sequence, recording it is enough to
  replay a run (ADR-0007) and, later, to resume one (V2).
- **Inspectability.** The state is a value that can be printed, diffed and shown in tooling.
- **Swappable execution.** Live, replay and (later) durable interpreters share one machine.

## How
- `RunState` holds the phase, step count, transcript, usage ledger, pending calls and policy decisions.
- `transition` is total: invalid input yields a `Failed(ProtocolViolation)` outcome, never an exception.
- The interpreter is a loop over an FS2 stream: command in, observation out, journal append, transition,
  publish events.

## Why not
- **A plain effectful loop** (what Rig, sttp-ai and most frameworks use): simpler to write, but rules are
  tested only through effects, and replay needs mocks at every boundary.
- **Free monad or tagless-final program per agent:** expressive, but a program value is opaque; it cannot be
  serialized or resumed mid-way without the machinery a state machine gives for free.
- **A graph DSL (LangGraph-style) now:** branching agents are not yet a proven need; a linear loop machine can
  become a node type later.

## Trade-off
More types up front (state, observation, command, event) and some boilerplate in the interpreter. Agent
authors do not see this; they configure an agent and get a stream.

## Revisit when
The machine becomes hard to extend for new behaviours (handoffs, sub-agents). Then consider composing machines
rather than growing one.
