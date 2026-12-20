# ADR-0003: Separate observations, commands, events, state and outcomes

Status: Proposed

## What
Five distinct types, never reused for each other's purpose:

- `Observation`: a fact from outside the machine (a model chunk, model completed or failed, tool finished,
  approval decided, deadline reached, cancel requested). The journal is a sequence of these.
- `Command`: what the machine asks the interpreter to do (`CallModel`, `ExecuteTool`, `RequestApproval`, `Abort`).
- `RunEvent`: the public notification stream for observers.
- `RunState`: the machine's current state.
- `Outcome`: the terminal result (`Succeeded`, `Stopped`, `Failed`, `Cancelled`).

## Why
- Mixing inputs and outputs is the usual source of replay bugs: if an event is both a record and a trigger,
  replaying it re-triggers effects.
- `RunEvent` is public API and will evolve for users (new event kinds, richer fields). The journal format
  (`Observation`) must stay stable for replay and persistence. Separating them lets each evolve at its own pace.
- Outcomes distinguish expected stops (budget, denial) from failures, so callers do not catch exceptions to learn
  a budget ran out.

## How
- Sealed enums for each; every command carries a `CommandId`, every observation names the `CommandId` it
  answers (or none, for external signals like cancel).
- `RunEvent` is produced only by the transition function (text deltas included, since chunks are observations);
  it is never fed back. Replay equality of events is therefore a property of the machine alone.

## Why not
- **Event sourcing with events as the only vocabulary:** fits persistence but conflates "what happened outside"
  with "what we decided", which is what replay must keep apart.
- **Exceptions for budget stops:** hides an expected outcome in the error channel.

## Trade-off
More types to learn for contributors. Users mostly see `RunEvent` and `RunResult`.

## Revisit when
Not expected; this is foundational.
