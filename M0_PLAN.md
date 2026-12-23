# M0 plan: executable execution model

Status: approved 2026-12-20, with seven refinements incorporated below (marked R1–R7). Increments 0–2 in
progress; increment 3 waits for review of the execution model.

Refinements from the review:

- R1. Run termination is separate from delivery of terminal events (ADR-0016).
- R2. Fiber ownership and abandonment are validated with focused Cats Effect tests; fibers are not transferred
  between supervisors (ADR-0004).
- R3. Timeouts do not claim to stop uncancelable or non-cooperative tools (ADR-0005).
- R4. Every model invocation, including retries, counts against `maxModelCalls` (ADR-0006).
- R5. The journal preserves observed order of chunks, parallel tool completions, cancel and deadline signals
  (ADR-0007).
- R6. Unknown outcomes of side effects are explicit and never repeated automatically (ADR-0015).
- R7. Cancellation, deadlines and finalization cannot deadlock on a full event channel (ADR-0016).

## Progress

| Increment | State | Commit message |
|---|---|---|
| 0. Build skeleton | Done | Increment 0: build skeleton |
| 1. Core data model | Done | Increment 1: core execution data model |
| 2. Pure transition | Done, reviewed | Increment 2: pure state transition function |
| Review fixes | Done | Review fixes: unambiguous replies, frozen outcomes, preserved uncertainty |
| 3. Budgets | Done | Increment 3: execution budgets in the machine |
| 4. Policies and approval | Done | Increment 4: tool policies and approval in the machine |
| 5. Typed tools and scripted provider | Done | Increment 5: provider SPI, typed tools and the scripted model |
| 6. Sequential interpreter | Done, reviewed | Increment 6: sequential Cats Effect interpreter |
| Refinements, and 7. Parallel tools and timeouts | Done, reviewed | Increment 7: bounded parallel tools and per-tool timeouts |
| 8. Cancellation, finalization and abandonment | Done, merged | Increment 8: cancellation, finalization and abandonment |
| Type safety and quickstart | Done, merged | Type safety: strict equality, typed validation errors; README quickstart |
| Identity, README and model-integration review | Done, merged | Docs: SIG identity, developer README, model integration review |
| 9. Journal and replay | Done, merged | Increment 9: versioned journal and verified replay |
| 10. Demo and retrospective | Done, awaiting review | Increment 10: M0 demo and retrospective |

Deviations so far, each reflected in ARCHITECTURE.md:

- `sig-testkit` is created in increment 5 instead of 0; an empty module would only add publishing surface.
- Cats Effect and FS2 are not dependencies yet (increment 5).
- No Circe codec for `Command`: commands are derived, never stored. Added if replay divergence reports need it.
- Input validation (non-empty; every tool result answers an earlier call) and reuse protection for call ids in
  the input were added in increment 2; the plan did not mention them.
- Review fixes: a reply with ambiguous call ids is rejected whole (counts as a failed attempt); tools aborted
  in flight become `Unknown(AbortedInFlight)`; `ToolSpec.onUnknown` makes halting configurable for read-only
  tools; `StopReason.UnknownSideEffect` became `UnknownToolOutcome(call, effect, reason)`.
- Increment 3: `UsageReport.Unreported` was removed in favour of `Estimated`, computed by the machine itself
  (`TokenEstimate`) rather than passed in observations; `Budget.maxOutputTokensPerCall` and
  `CallModel.maxOutputTokens` were added; the tool budget is all or nothing per batch; `maxToolCalls = 0` is
  allowed.
- Increment 4: policy lives on `ToolSpec.policy`, denial behaviour on `AgentSpec.onDenial` (`DenialPolicy`)
  rather than a `HaltOnDenial` policy value; decisions carry the exact call and are applied only on an exact
  match; duplicate, stale and unexpected decisions are ignored with an event instead of failing the run; a
  denied call is answered with a new `ToolResultContent.Denied`.
- Increment 5: a separate `sig-runtime` module holds the SPI and the interpreter, so `sig-core` stays free of
  Cats Effect; `sig-testkit` is created now and also holds the runtime's end-to-end tests. `Tool.prepare` splits
  validation from execution. Unexpected exceptions from side-effecting tools are `Unknown(FailedDuringExecution)`.
- Increment 7: the concurrency bound is enforced by the machine (`Queued` batch entries), not with
  `parTraverseN` in the interpreter, so it is replayable and property-tested. A per-tool timeout cancels the
  body and waits for it to stop, holding the slot (the review asked that capacity never be released while the
  operation is active); an uncancelable body therefore reports its real outcome when it finishes instead of
  "keeps running and settles later". That case needs abandonment and moves to increment 8. The timeout is
  `Tool.withTimeout`, runtime configuration, not part of `ToolSpec`.
- Increment 9: replay is a pure function (`Replay.run`) rather than a `ReplayInterpreter`, so no effect is
  reachable during replay by construction. The journal moved from `sig-runtime` to `sig-core`, gained a
  format header and per-entry command digests (SHA-256 of canonical JSON) instead of storing commands. The
  header has no agent hash: divergence is found by the commands, at the first entry they differ. The
  end-to-end property runs 40 generated scripts under `TestControl` rather than ScalaCheck in the testkit.
- Increment 10: the demo is a new `SupportAgentDemo` rather than an extension of `LiveRunDemo`, so each stays
  short. The generated interpreter schedules were raised from 40 to 200 cases to meet exit criterion 2. The
  retrospective is [docs/M0_RETROSPECTIVE.md](docs/M0_RETROSPECTIVE.md).
- After increment 8: the build compiles with `-language:strictEquality` (data types derive `CanEqual`;
  functions, fibers and tools deliberately do not). Validation returns typed problems (`InvalidAgentSpec`,
  `InvalidAgent`, `InvalidRuntimeConfig`) instead of strings. `RunResult` carries its outcome, so
  `RunResult.outcome` is total, and the machine has no `Option.get`, `isInstanceOf` or unreachable branches.
  A property test then found that a history with an unanswered or misnamed tool call was accepted as input;
  the machine now rejects it.
- Increment 8: the execution lifecycle (`Running`, `CancelRequested`, `Abandoned`, `Terminated`) is in the
  pure machine, driven by new `ToolTimedOut` and `ToolAbandoned` observations, rather than only in the
  interpreter. `ToolSettledLate` became `ToolTerminated`, plus `ToolCancellationRequested` and `ToolAbandoned`
  events. An abandoned execution keeps its run-level slot until it terminates, and a new runtime-level permit
  (`RuntimeConfig.maxToolBodies`) bounds bodies across runs (ADR-0018). `RunHandle.settled` is new. Sig does
  not "transfer survivors": bodies are owned by the runtime from the start, and a keeper records late
  terminations. An uninterruptible tool cannot have a timeout. The plan's "a consumer that stops pulling
  cancels the run" and the deadline and full-input-queue cases were already covered in increment 6.
- Review refinements before increment 7: `ToolPreparationFailed` (separate from execution outcomes) and
  impossible execution transitions rejected by the machine; `ApprovalUnavailable` distinct from a denial;
  enforced single-consumer events; `InterpreterFailure.unresolved`; the start boundary defined and tested;
  journal memory documented.
- Increment 6: a `ToolStarted` observation and start handshake distinguish requested from started tools; a
  requested tool aborted before it started is not an unknown outcome. `ModelCallStarted` was renamed
  `ModelCallRequested`. `Abort` is carried out by the run's teardown rather than per command, because it is only
  issued when the run finishes. Tools run in the runtime supervisor already, but teardown waits for a cancelled
  tool without a bound until increment 8. Interpreter failures fail `result` with `InterpreterFailure` instead of
  inventing an outcome. Approver failures are denials.
- `RunState` tracks `unknownOutcomes` and `lateSettlements` (instead of only post-finish settlements), because an
  unknown outcome can settle while the run is still going.

## Goal

Prove, with running code and tests, that an agent run can be a pure state machine driven by an effectful
interpreter that enforces budgets, owns its resources, handles cancellation honestly and replays offline
without repeating side effects.

## In scope

Scala 3, Cats Effect 3, FS2, Circe; the pure machine; live and replay interpreters; a scripted LLM provider;
typed tool invocation with hand-written JSON schemas; budgets; the typed `RunEvent` stream; cancellation and
finalization; in-memory journals; MUnit, munit-cats-effect and ScalaCheck tests.

## Out of scope

Real LLM providers, HTTP, schema derivation, structured final output, persistence, MCP, OpenTelemetry,
distribution, API polish, published artifacts.

## Principles for M0

- Working execution model over API polish. All packages are `sig.internal` or marked experimental; nothing is
  frozen.
- Each increment is merged only with its tests green, and each can be demoed alone.
- When an increment shows a design in ARCHITECTURE.md is wrong, update the document and the ADR in the same
  change.

## Increments

Each increment lists What, Why, How, Why not, and its acceptance tests.

### 0. Build skeleton (0.5 day)

- **What:** sbt build, modules `sig-core` and `sig-testkit`, Scala 3.3 LTS, Circe, MUnit, ScalaCheck,
  scalafmt, GitHub Actions CI. Cats Effect, FS2 and munit-cats-effect are added in increment 5, when the first
  effectful code arrives, so the pure machine provably does not depend on them.
- **Why:** every later increment needs CI to be meaningful.
- **How:** sbt-typelevel defaults, MiMa disabled until 0.1.0, `-Werror` with unused warnings.
- **Why not Mill or scala-cli:** sbt-typelevel gives CI, headers and publishing settings ready-made (ADR-0001).
- **Accept when:** CI runs `compile`, `test`, `scalafmtCheckAll` on a placeholder test.

### 1. Core data model (2 days)

- **What:** `Message`, `ToolCall`, `ToolOutcome` (`Succeeded`, `Failed`, `Unknown(reason)`), `ToolSpec` (with
  `ToolEffect` and `CancellationMode`), `Usage`, `LedgerEntry`, `Budget` (with `maxModelCalls`), `RetryPolicy`,
  `AgentSpec`, `Observation` (streaming chunks as separate observations, R5), `Command` (including `Abort`),
  `RunEvent`, `RunState`, `Phase`, `Outcome`, `StopReason`, ids.
- **Why:** the vocabularies of ADR-0003 must exist and serialize before anything can be journalled.
- **How:** Scala 3 enums and case classes; opaque types for ids; Circe codecs for `Observation`, `Command` and
  `RunEvent`.
- **Why not generic codecs everywhere:** only journal types need stable JSON; others stay unencoded for now.
- **Accept when:** ScalaCheck generators exist for every journal type; encode then decode is identity for 1,000
  generated values each.

### 2. Pure transition: happy paths (2 days)

- **What:** `transition` for start, streamed chunks, final text reply, tool-call reply, tool results, next
  step, model failure with retry, deadline, cancel, protocol violations, and unknown tool outcomes (R6).
- **Why:** the core of the design; if this is awkward, the design is wrong and it is cheap to change now.
- **How:** total function returning `Transition(state, commands, events)`; protocol violations become
  `Failed(ProtocolViolation)`.
- **Why not start with the interpreter:** effects would hide whether the machine alone is coherent.
- **Accept when:** example tests cover each phase transition in ARCHITECTURE.md section 3.1, including retries
  and the invalid transitions (wrong phase, unknown command id, duplicate start); properties over arbitrary
  observation sequences: never throws; terminal state is absorbing; exactly one `RunFinished`; each tool call id is
  executed at most once (R6); command ids are unique; an `Unknown` outcome of a side-effecting tool stops the
  run and is never followed by another `ExecuteTool` (R6); the same sequence always yields the same trace.

### 3. Budgets in the machine (2 days)

- **What:** `maxSteps`, `maxToolCalls`, `maxTotalTokens` with the estimate, observed and enforced semantics of
  ADR-0006; usage ledger marking `Observed` versus `Estimated`.
- **Why:** budgets are a headline guarantee and must be enforced where they can be tested purely.
- **How:** checks before emitting `CallModel` and `ExecuteTool`; `StopReason.BudgetExhausted(limit, ledger)`;
  a characters-per-token estimator injected through observations.
- **Why not enforce in the interpreter:** that would make the guarantee depend on effect ordering.
- **Accept when:** properties over generated scripts: model calls, counting every retry, never exceed
  `maxModelCalls` (R4); executed tools never
  exceed `maxToolCalls`; no `CallModel` is issued when observed usage plus the next estimate exceeds
  `maxTotalTokens`; every stop names the limit that triggered it.

### 4. Tool policies and approval in the machine (1.5 days)

- **What:** `Auto`, `RequireApproval`, `Deny`, `HaltOnDenial`; `RequestApproval` command; approval observations;
  synthetic "denied" tool results.
- **Why:** "a denied tool never runs" must be a property of a pure function.
- **How:** classification of each requested call against its tool's policy; mixed batches (some auto, some
  approval) wait until all decisions arrive.
- **Why not approve in the interpreter:** the decision would not be in the journal, so replay could not check it.
- **Accept when:** property: no `ExecuteTool` for a denied or unapproved call, for any script and any approval
  sequence; example: the corrected refund scenario in ARCHITECTURE.md section 11 passes at machine level.

### 5. Typed tools and the scripted provider (2 days)

- **What:** `ChatModel[F]` SPI (stream of chunks); `ScriptedModel` in `sig-testkit`; `Tool[F, In, Out]` with a
  Circe `Decoder[In]`, `Encoder[Out]`, hand-written JSON schema, policy and `CancellationMode`.
- **Why:** the interpreter needs both sides to exist; typed decoding is the first defence against untrusted
  model output.
- **How:** the scripted model emits chunks, can delay chunks under `TestControl`, fails on unexpected calls, and
  exposes `assertExhausted`. Decode failure yields a tool error result returned to the model.
- **Why not schema derivation now:** deferred to ADR-0011's investigation; hand-written schemas are enough to
  exercise the path.
- **Accept when:** a malformed tool argument never reaches the tool body and becomes an error result; the
  scripted model rejects calls beyond its script.

### 6. Live interpreter, sequential (2.5 days)

- **What:** the interpreter loop: command, effect, observation, journal append, transition, publish; the
  `RunEvent` stream with text deltas; `runToEnd` returning `RunResult` (outcome, transcript, ledger, events,
  journal).
- **Why:** first end-to-end run.
- **How:** FS2 stream with a bounded channel; a stream-scoped `Supervisor`; all observations timestamped from
  `Clock[F]`.
- **Why not a while-loop over `IO`:** the stream scope is the resource owner (ADR-0004).
- **Accept when:** a scripted three-step run with two tools produces the expected events and outcome; property:
  the live trace equals `Machine.run` over the recorded journal; `RunHandle.result` completes on every exit path
  (success, failure, cancellation, consumer gone) (R1); a consumer that takes 3 events cancels the run and
  `result` reports `Cancelled(ConsumerGone)` although no such event was delivered (R1).

### 7. Parallel tools and timeouts (2 days)

- **What:** parallel execution of a batch of tool calls bounded by `maxConcurrentTools`; per-tool timeouts.
- **Why:** parallel tool calls are common; concurrency is where ownership bugs appear.
- **How:** `parTraverseN` under the run supervisor; completion order recorded as observed.
- **Why not unbounded parallelism:** tools hit external rate limits and resources.
- **Accept when:** under `TestControl` with randomized tool durations, concurrent executions never exceed the
  limit (measured with a `Ref` counter); the journal records completions in the order the sequencer accepted
  them (R5); a tool past its timeout yields `Unknown(TimedOut)`, and a test shows that an uncancelable tool body
  keeps running after the timeout and settles later (R3).

### 8. Deadline, cancellation and finalization (3 days)

- **What:** run deadline; consumer-side cancellation; `cancelGrace`; `Cooperative` and `Uninterruptible` modes;
  `ToolAbandoned`; the background supervisor in `SigRuntime`.
- **Why:** the guarantees of ADR-0005 are the product; they need adversarial tests.
- **How:** deadline timer feeding `DeadlineReached`; on cancel, cancel tools and the model stream in parallel,
  race each against `cancelGrace`, transfer survivors.
- **Why not await all tools:** a hung tool would hang cancellation (ADR-0005).
- **First task (R2):** focused learning tests of Cats Effect semantics, before any interpreter code relies on
  them: supervisor release cancels children and waits for them; `fiber.cancel` and `timeout` wait for an
  uncancelable region; a fiber started in a long-lived supervisor survives release of the scope holding its handle;
  `IO.blocking` is not interrupted, `IO.interruptible` is.
- **Accept when** (all under `TestControl`, finalizers tracked with a `Ref`):
  - cancelling mid-model-stream finalizes the stream and yields `Cancelled`;
  - a cooperative tool is cancelled and its finalizer runs;
  - a tool blocking in an uncancelable region is reported `Unknown(Abandoned)` after `cancelGrace`, the run ends,
    and its later completion is recorded as a late settlement (R2, R3);
  - an `Uninterruptible` tool is awaited and is not started after cancel;
  - a consumer that stops pulling (`take(3)`) cancels the run;
  - the deadline yields `Stopped(BudgetExhausted(WallTime))`;
  - no fiber outlives the run except reported abandoned tools, which remain owned by the runtime supervisor (R2);
  - a consumer that never pulls, with a full event channel, does not prevent the deadline from finishing the run
    within deadline + `cancelGrace`, and `result` completes (R7);
  - a cancel signal sent while the input queue is full is still accepted (R7).

### 9. Journal and replay (3 days)

- **What:** the journal (header plus observations), Circe round-trip, `ReplayInterpreter`, `ReplayDivergence`.
- **Why:** offline determinism is a headline guarantee and the base for durability later (ADR-0007).
- **How:** replay pops the next observation for each command and checks its `CommandId` and command hash; tools
  and model in replay are stubs that fail if invoked.
- **Why not compare only final outcomes:** event-level equality catches ordering bugs that outcome equality hides.
- **Accept when:**
  - property: for generated scripts with random tool latencies and approval decisions, replaying the recorded
    journal yields identical events and outcome;
  - property: no model call, tool body, approval or real clock read happens during replay;
  - a journal serialized to JSON and read back replays identically;
  - a journal with interleaved chunks, tool completions and a cancel signal replays in exactly that order (R5);
  - an `Unknown` tool outcome replays as unknown and the tool body is not invoked (R6);
  - changing the agent (removing a tool, changing a policy) makes replay fail with `ReplayDivergence` at the
    first differing command.

### 10. Demo and retrospective (1.5 days)

- **What:** a runnable example (support agent with a read tool, a write tool needing approval, a budget and a
  cancellation), plus a written retrospective.
- **Why:** the review needs to see the model working and know what changed in the design.
- **How:** `sig-examples` module, not published; ARCHITECTURE.md and ADRs updated with what M0 taught.
- **Accept when:** the example runs from `sbt` with no network; the retrospective lists every deviation from
  this plan and every open question for M1.

## M0 exit criteria

1. All increment acceptance tests pass in CI, with no network access.
2. Property tests run with at least 1,000 cases for machine properties and 200 for interpreter properties.
3. ARCHITECTURE.md and the ADRs match the code, with changes explained.
4. The review agrees the execution model is fit to build M1 on, or names what must change.

## Estimate

About 22 working days, roughly 4 weeks for two engineers with review time; increments 2 to 4 and 5 can
proceed in parallel after increment 1. This is longer than the 2 weeks in the first proposal because M0 now
includes replay, cancellation and budgets as working code rather than a spike.

## Risks in M0

- **The machine grows too many phases.** Mitigation: if `transition` exceeds roughly 400 lines, split by phase
  into separate functions before adding features.
- **TestControl tests become brittle.** Mitigation: assert on events and recorded `Ref` state, not on exact
  virtual times, except for deadline tests.
- **Uncancelable tool tests are hard to make deterministic.** Mitigation: simulate with `IO.uncancelable` plus
  `IO.sleep` under `TestControl`; one real `IO.blocking` test runs outside `TestControl` with a generous timeout.
- **Replay equality fails on incidental fields.** Mitigation: keep timestamps and ids inside observations so they
  are replayed, not regenerated.

## Questions for the review

1. Is `Cooperative` versus `Uninterruptible` the right tool cancellation model, and is 5 s a sensible default
   `cancelGrace`?
2. Should a denied tool return a synthetic result to the model by default (proposed), or stop the run?
3. Is end-to-end backpressure from the event consumer to the model stream the right default?
4. Scala 3.3 LTS or the latest Scala 3 for M0?
