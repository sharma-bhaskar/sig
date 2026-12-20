# ADR-0013: Tool safety by constructor and policy

Status: Accepted for M0 (machine part implemented in increment 4)

## What
`ToolSpec.readOnly` (later `Tool.read`) defaults to `ToolPolicy.Auto`; `ToolSpec.sideEffecting` (later
`Tool.write`) defaults to `ToolPolicy.RequireApproval`. `Deny` is available per tool, and `DenialPolicy.Halt`
per agent (the default, `ReportToModel`, returns a structured `Denied` result to the model). Policies are evaluated in the pure machine. Tool inputs are typed: arguments from
the model are decoded with a Circe `Decoder[In]` before the tool can run.

## Why
- The safety default comes from choosing a constructor, with no type-level machinery.
- Evaluating policy in the pure machine makes "a denied tool never runs" a property test, not a hope.
- Model output is untrusted; decoding before execution is the first validation boundary.

## How
- `RequestApproval(id, call)` names the exact call; a decision is applied only if it names the same id and an
  identical call. Anything else (duplicate, stale, unexpected, tampered) is ignored with `ApprovalIgnored` and
  authorizes nothing. The first applied decision is final. See ARCHITECTURE.md section 11.
- Decode failure becomes a tool error result returned to the model, counted against `maxToolCalls`.
- `Approver[F]` is an effect (`ToolCall => F[Decision]`); `Approver.denyAll`, `allowAll` and scripted
  approvers ship for tests.

## Why not
Capability types or effect rows per tool give stronger guarantees at a large API cost most users will not pay.

## Trade-off
A write tool mislabelled as read bypasses approval. Mitigated by documentation and examples.

## Revisit when
Users ask for finer-grained capabilities (for example, per-argument approval rules).
