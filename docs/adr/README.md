# Architecture decision records

Each ADR states What, Why, How, Why not, the trade-off, and when to revisit. Status values:
Proposed (awaiting review), Accepted, Superseded. All are Proposed until the M0 plan review.

| ADR | Title | Status |
|---|---|---|
| [0001](0001-scala3-cats-effect.md) | Scala 3 and Cats Effect 3, shallow effect polymorphism | Proposed |
| [0002](0002-pure-state-machine.md) | Agent execution as a pure state machine with a separate interpreter | Proposed |
| [0003](0003-four-vocabularies.md) | Separate observations, commands, events, state and outcomes | Proposed |
| [0004](0004-resource-ownership.md) | Resource ownership and lifecycle | Proposed |
| [0005](0005-cancellation-guarantees.md) | Layered cancellation and timeout guarantees | Proposed |
| [0006](0006-budgets.md) | Estimates, observed usage and enforceable limits | Proposed |
| [0007](0007-deterministic-replay.md) | Deterministic replay from an observation journal | Proposed |
| [0008](0008-streaming-primitive.md) | Streaming is the provider primitive | Proposed |
| [0009](0009-provider-options.md) | Provider-specific features through typed options | Proposed |
| [0010](0010-http-port.md) | HTTP behind a port | Proposed |
| [0011](0011-json-schema.md) | Evaluate existing JSON Schema derivation before building | Proposed (investigation in M1) |
| [0012](0012-adapt-existing-libraries.md) | Adapt existing Scala LLM libraries through the provider SPI | Proposed (investigation in M1) |
| [0013](0013-tool-safety.md) | Tool safety by constructor and policy | Proposed |
| [0014](0014-distribution-deferred.md) | Pekko and distributed execution deferred, not excluded | Proposed |
| [0015](0015-unknown-side-effects.md) | Unknown side-effect outcomes are explicit and never repeated | Proposed |
| [0016](0016-termination-vs-delivery.md) | Run termination is independent of event delivery | Proposed |
| [0017](0017-transcript-vs-projection.md) | The execution transcript is a record; continuation uses a separate projection | Accepted (projection deferred) |
| [0018](0018-execution-lifecycle.md) | Tool execution lifecycle, run-level slots and runtime-level permits | Proposed |
