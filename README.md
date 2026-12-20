# Sig (working name)

A Typelevel-native runtime for executing LLM agents: inspectable, bounded, cancellable and replayable.

Pre-release, not yet published. The pure execution state machine is implemented and tested (M0 increments
0–4); the Cats Effect interpreter, providers and public API are in progress. Read in this order:

1. [ARCHITECTURE.md](ARCHITECTURE.md): the execution model and its guarantees
2. [docs/adr/](docs/adr/README.md): architecture decision records
3. [M0_PLAN.md](M0_PLAN.md): the first milestone and its progress
4. [ROADMAP.md](ROADMAP.md): V0 to V2, as a hypothesis

## Development

Requires JDK 17 or later and sbt.

```sh
sbt test        # compile and run all tests
sbt prePR       # add license headers, format sources, regenerate the CI workflow
sbt examples/run
```

CI runs header, formatting, workflow, test, binary-compatibility and scaladoc checks with warnings as errors.
