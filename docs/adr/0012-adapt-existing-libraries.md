# ADR-0012: Adapt existing Scala LLM libraries through the provider SPI

Status: Proposed. Investigation scheduled in M1.

## What
Before writing first-party provider adapters, test whether `ChatModel[F]` can be implemented on top of existing
clients, so Sig reuses their provider coverage.

## Initial assessment (to verify in M1)
- **sttp-ai** ([repo](https://github.com/softwaremill/sttp-ai)): OpenAI, Claude and Gemini clients, effect
  polymorphic over sttp backends, with fs2 streaming modules. Promising: streaming maps to `Stream[F, _]`, and
  cancellation should propagate through the sttp backend. Version 0.x, so API churn is a risk.
- **llm4s** ([repo](https://github.com/llm4s/llm4s)): 18 providers behind an SPI, `Result`-based. Wrapping a
  synchronous or callback API in `IO.interruptible` or `IO.async` is possible, but cancellation and streaming
  guarantees would be weaker. Would be labelled as such.

## Criteria for an adapter
1. Streaming exposed as, or convertible to, an FS2 stream with backpressure.
2. Cancelling the stream closes the underlying connection (verified with a test server).
3. Usage reported on completion; tool-call deltas available.
4. Access to raw provider fields for `ProviderOptions`.
5. Dependency footprint acceptable for an optional module.

## Why
Provider breadth is the incumbents' strength and Sig's weakness. Duplicating it spends maintainer time on what
does not differentiate Sig.

## Why not adapt only
An adapter inherits the wrapped library's bugs, release cadence and guarantees. Sig keeps one first-party
adapter (likely Anthropic or OpenAI) as the reference for its guarantees and conformance suite.

## Trade-off
Adapters that fail criterion 2 must be documented as weaker on cancellation.

## Revisit when
After the M1 spike, record which libraries pass and update this ADR.
