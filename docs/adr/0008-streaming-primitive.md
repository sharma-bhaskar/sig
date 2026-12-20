# ADR-0008: Streaming is the provider primitive

Status: Proposed

## What
`ChatModel.stream(request): Stream[F, ChatChunk]` is the one required operation. Non-streaming completion is a
fold over the stream.

## Why
One code path for providers and the interpreter; streaming bugs, especially streamed tool calls, show up in
every test instead of only in streaming tests.

## How
In M0 the `ScriptedModel` emits chunks (optionally with scripted delays under `TestControl`). The interpreter
folds chunks into one `ModelReplied` observation and forwards text deltas as events.

## Why not
Separate `complete` and `stream` implementations per provider drift apart.

## Trade-off
Small overhead for non-streaming use; a provider feature that exists only unstreamed needs an adapter that
emits one chunk.

## Revisit when
A provider needs a capability that cannot be expressed as chunks.
