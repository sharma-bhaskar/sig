# ADR-0010: HTTP behind a port

Status: Proposed (applies from M1)

## What
Core defines a small `HttpPort[F]` (request in, streamed bytes out). `sig-http4s` (Ember) is the default
implementation. Core has no HTTP dependency.

## Why
Keeps core small and lets sttp or JDK-client users plug in their stack.

## Why not
Depending on http4s or sttp in core fixes users' dependency versions.

## Trade-off
One more abstraction to maintain.

## Revisit when
ADR-0012 concludes that most provider access goes through an existing library; then the port may only be needed
by first-party adapters.
