# ADR-0011: Evaluate existing JSON Schema derivation before building our own

Status: Proposed. Investigation scheduled in M1; M0 uses hand-written schemas.

## What
Do not write a schema derivation library until existing options fail clear criteria.

## Candidates
- Tapir `Schema` derivation plus sttp-apispec's `TapirSchemaToJsonSchema` and its Circe codec
  ([docs](https://tapir.softwaremill.com/en/stable/docs/json-schema.html)). sttp-ai already uses this route
  for structured outputs and tools ([docs](https://sttp-ai.softwaremill.com/other/json-schemas.html)).
- Kindlings' tapir-schema-derivation, a drop-in replacement for `Schema.derived`
  ([docs](https://kindlings.readthedocs.io/en/stable/tapir-schema-derivation/)).
- llm4s's `llm4s-schema-derivation` (`derives SchemaOf`), if it can be used without the rest of llm4s.
- Others found during the investigation.

## Criteria
1. Output passes OpenAI strict structured-output rules and Anthropic tool input validation, with or without a
   post-processing pass Sig owns.
2. Covers case classes, Scala 3 enums, sealed traits, `Option`, collections, nested and recursive types (with a
   depth limit), and field descriptions.
3. Dependency footprint acceptable for an optional module (core stays free of it).
4. Maintained, with a compatible license.

## How
Write a fixture suite of about 30 types, run each candidate, validate against both providers' rules, and record
results in this ADR.

## Why not build first
A derivation library is a project in itself; a well-maintained one already exists for the Typelevel/sttp
ecosystem. Owning a small post-processing step is cheaper than owning derivation.

## Trade-off
A dependency on tapir-core in an optional module.

## Revisit when
No candidate meets criteria 1 and 2 with a post-processing pass under roughly 300 lines.
