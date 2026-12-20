# ADR-0001: Scala 3 and Cats Effect 3, shallow effect polymorphism

Status: Proposed

## What
Publish for Scala 3 only. Public APIs take `F[_]` with the narrowest Cats Effect typeclass that works
(`Async` for the interpreter, `Concurrent` or `Temporal` where enough). FS2 for streams. No ZIO or direct-style
(Ox) support modules.

## Why
- Sig's differentiation is Cats Effect semantics: cancellation, `Resource`, `Supervisor`, `TestControl`.
- Scala 3 enums, opaque types and `derives` keep the model layer small.
- `F[_]` costs little in a library and lets users with their own `F` (or `Kleisli` stacks) adopt Sig.

## How
- sbt with sbt-typelevel for CI, MiMa (from 0.1.0), headers and publishing.
- Compile target: Scala 3.3 LTS, so downstream projects on LTS can depend on Sig. Revisit if a needed feature
  exists only in a newer Scala 3 release.
- The pure machine has no `F` at all; only the interpreter does.

## Why not
- **IO-only:** simpler signatures, but blocks users with custom effect stacks; the saving is small.
- **ZIO or Ox support:** sttp-ai already serves those users; three effect systems triple the test matrix.
- **Scala 2.13 cross-build:** loses enums, opaque types and `derives`, which is most of the model layer.

## Trade-off
Excludes ZIO and Scala 2.13 users by design.

## Revisit when
Several production users ask for ZIO interop; then consider a thin `sig-zio-interop` built on
`zio-interop-cats`, not a native port.
