# ADR-0014: Pekko and distributed execution deferred, not excluded

Status: Proposed

## What
No Pekko integration and no distributed orchestration in V0. The design keeps both possible: the pure machine
and the observation journal are exactly what a durable or distributed executor needs.

## Why
- Most teams need durable single-process execution (resume after restart) long before multi-node coordination.
- Distribution adds failure modes (split brain, at-least-once delivery) that would dominate the V0 effort.

## How the door stays open
- The machine is serializable state plus a pure function, so a Pekko persistent actor or a cluster-sharded entity
  could host it: observations become persisted events, commands become effects.
- The journal format is versioned before any persistence ships.
- No core type assumes a single JVM (ids are values, not object identity).

## Why not now
No user evidence yet; premature distribution is listed as a risk in the brief itself.

## Revisit when
Durable execution (V2) ships and users report needing cross-node scheduling, or a Pekko user offers to maintain
an integration module.
