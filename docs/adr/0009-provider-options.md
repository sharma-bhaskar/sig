# ADR-0009: Provider-specific features through typed options

Status: Proposed (applies from M1)

## What
`ChatRequest` has common fields plus `ProviderOptions`, a typed map keyed per provider, and providers expose
`capabilities` as runtime data. Unsupported options fail before the request is sent.

## Why
Prompt caching, reasoning budgets and native structured output are where production value lies. A lowest
common denominator pushes users off the library.

## Why not
Type-level capability tracking puts provider types into every signature for little gain.

## Trade-off
Some misconfigurations are caught at runtime rather than compile time.

## Revisit when
Capabilities converge across providers enough to promote an option into the common request.
