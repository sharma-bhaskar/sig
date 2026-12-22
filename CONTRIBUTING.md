# Contributing to SIG

Thank you for your interest. SIG is pre-release, and its design is still moving, so the most useful
contributions right now are issues: use cases, provider requirements, and places where the design does not
fit what you need.

## Before you start

- For anything beyond a small fix, open an issue first so we can agree on the approach.
- Read [ARCHITECTURE.md](ARCHITECTURE.md) and the relevant [ADRs](docs/adr/README.md). Changes to the
  execution model, guarantees or public API need an ADR, new or revised.
- The pure state machine (`sig-core`, `sig.machine`) must stay pure: no effects, no clocks, no randomness.

## Building

Requires JDK 17 or later and sbt.

```sh
sbt test     # compile and run all tests
sbt prePR    # add license headers, format sources, regenerate the CI workflow
```

CI checks headers, formatting, the generated workflow, tests, binary compatibility and scaladoc, with
warnings as errors, and runs every example. Run `sbt prePR` and `sbt test` before opening a pull request.

## Guidelines

- **Tests:** behaviour changes come with tests. Machine changes need property tests
  (`MachinePropertiesSuite`); timing behaviour needs `TestControl` tests, never real sleeps.
- **Types:** the build uses strict equality; prefer ADTs and typed errors to strings and exceptions; no
  `Option.get`, `asInstanceOf` or `null` in main code.
- **README examples:** every `scala` block in README.md must be a marked snippet of a compiled example
  (`// snippet:name` … `// end:name` in `modules/examples`). `ReadmeSnippetsSuite` enforces this.
- **Honesty:** do not document planned features as implemented, or guarantees SIG cannot give.
- **Commits:** one logical change per commit, with a message that says what changed and why.

## License

By contributing, you agree that your contributions are licensed under the Apache License 2.0.
