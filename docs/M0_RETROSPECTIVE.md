# M0 retrospective

M0 set out to prove the execution model: a pure state machine driven by a Cats Effect interpreter, with
budgets, policies and approval, bounded parallel tools, honest cancellation and verified replay. All offline,
with a scripted model. This document records what was built, how it compares to the plan, what M0 taught, and
what M1 must decide. It is input for the M0 review (exit criterion 4), not its conclusion.

## What exists

| Module | Main code | Tests | What it holds |
|---|---|---|---|
| `sig-core` | ~1,900 lines | ~2,600 lines | Data model, the pure machine, budgets, policies, journal and replay. No effects. |
| `sig-runtime` | ~1,200 lines | ~650 lines | Provider SPI, typed tools, the interpreter, `SigRuntime`, `RunHandle`. |
| `sig-testkit` | ~200 lines | ~1,600 lines | `ScriptedModel`, `Reply`, and the end-to-end interpreter tests. |
| `sig-examples` | ~800 lines | ~70 lines | Seven runnable examples, including the README's snippets and the M0 demo. |

There are 226 tests. The machine properties run 1,000 cases each, and the interpreter's generated-schedule
tests 200 each. CI runs every test and every example, with no network.

**The demo.** `sbt "examples/runMain sig.examples.SupportAgentDemo"` runs a support agent with a read tool
(`lookup_order`), a write tool that needs approval (`refund`), a budget and a cancellation:

- Two refunds arrive in one reply. The approval rule allows the $19.99 refund, which is made; it denies the $129
  refund, and the model is told so.
- A second run is cancelled while a slow carrier lookup is running. The lookup is stopped and its connection is
  closed before the run reports `Cancelled(Caller)`.
- Both runs replay exactly from their journals. The demo fails if any of this does not happen.

## Exit criteria

| Criterion | State |
|---|---|
| 1. All increment acceptance tests pass in CI, with no network | Met. The CI workflow runs the tests and all examples offline. |
| 2. At least 1,000 cases for machine properties, 200 for interpreter properties | Met. Raised the generated interpreter schedules from 40 to 200 in increment 10. |
| 3. ARCHITECTURE.md and the ADRs match the code, with changes explained | Met, to the best of our checking. Deviations are listed in M0_PLAN.md and in each ADR's revisions. |
| 4. The review agrees the execution model is fit for M1 | Open: for the review. |

## How M0 differed from the plan

The full list is in [M0_PLAN.md](../M0_PLAN.md), under Progress. The ones that changed the design:

1. **The machine owns more than planned.** The concurrency bound (`Queued` batch entries), the execution
   lifecycle (Running, CancelRequested, Abandoned, Terminated) and divergence detection all live in the pure
   machine rather than the interpreter. Each move made a behaviour replayable and property-testable. The
   interpreter is smaller than planned, and the machine larger.
2. **Replay is a pure function, not an interpreter.** `Replay.run(spec, journal)` has no effects in reach,
   so "no model, tool, approver or clock during replay" holds by construction rather than by testing.
3. **Unknown outcomes became a first-class concept** (ADR-0015). A side effect that may or may not have
   happened is never retried, reported as success, or forgotten; read-only tools can opt out of halting.
4. **Tool bodies belong to the runtime, not the run** (ADR-0018). A run can finish while an uncancelable body
   is still running; the runtime bounds bodies across runs and records late terminations in the journal.
5. **Termination is separate from delivery** (ADR-0016). Every run reaches an outcome, whether or not anyone
   reads its events.
6. **Stricter typing than planned.** Strict equality, typed validation problems, and a `RunResult` whose outcome
   is total.
7. **Larger than estimated.** The plan estimated about 22 working days. The added scope (abandonment, the
   runtime-wide body bound, type safety, replay divergence) came from reviews and was worth it, but the next
   estimates should assume review findings add a third.

## What worked

- **A pure machine first.** Most bugs were found by property tests on the machine before any effect existed,
  including one found late: the machine accepted a history with an unanswered tool call (increment 8 follow-up).
- **`TestControl` for time.** Timeouts, grace periods, deadlines and cancellations are tested in virtual time,
  deterministically. Running the whole suite 6 to 10 times per increment caught flaky tests early; the
  current suite passed every repeated run.
- **Writing down what SIG cannot guarantee.** Blocking or uncancelable code cannot be forcibly stopped, and
  shutdown is not bounded. Saying so in ADR-0005 and the README forced the honest designs above (abandonment,
  unknown outcomes) instead of guarantees that would not hold.
- **Compiled README snippets.** Every Scala block in the README is a marked snippet of a compiled, executed
  example, so the documentation cannot drift from the code.

## What did not work as well

- **Cats Effect edge cases cost time.** A fiber cancelled before it starts runs no `onCancel` finalizer, and racing
  paths could complete a run's settled result from the wrong one. Each produced a real bug, now pinned in
  `CatsEffectSemanticsSuite`. Expect more of these with HTTP streaming in M1.
- **The scripted model hides provider reality.** Real providers differ in tool-call ids, streaming shape,
  reasoning state and error semantics. [MODEL_INTEGRATION.md](MODEL_INTEGRATION.md) lists nine SPI
  limitations found by review alone; M1 will find more.
- **The journal keeps everything in memory** and contains prompts and tool outputs. That is fine for M0; it is
  not fine for long or sensitive runs (see issue #35).

## Answers proposed for the review questions

These are proposals; the review decides.

1. **`Cooperative` versus `Uninterruptible`, and a 5 s `cancelGrace`.** Keep both. Increment 8 showed the
   distinction is needed: an uninterruptible tool cannot have a timeout, and a cooperative one gets the grace
   period. 5 s remains a reasonable default; it is configurable.
2. **A denied tool returns a synthetic result to the model by default.** Keep it, as `ToolResultContent.Denied`,
   with `DenialPolicy` to stop the run instead. The demo shows why: the model can tell the customer what happened.
3. **End-to-end backpressure from the event consumer.** Keep it, now that termination is separate from delivery
   (ADR-0016): a slow consumer slows the run, but an absent consumer cannot stop it from finishing.
4. **Scala 3.3 LTS or the latest Scala 3.** M0 used 3.3 LTS with no problems. Still open as issue #31.

## ADRs ready to accept

The review is asked to move these from Proposed to Accepted, because M0 implemented and tested them:
ADR-0002 (pure machine), ADR-0003 (four vocabularies), ADR-0004 (resource ownership), ADR-0005 (cancellation
guarantees), ADR-0007 (deterministic replay), ADR-0016 (termination versus delivery) and ADR-0018 (execution
lifecycle). ADR-0001 waits on issue #31. ADR-0008 to ADR-0012 apply from M1. ADR-0014 stays deferred.

## What M1 must decide or build

Tracked as GitHub issues under the M1 milestone:

- **Decisions:** JSON Schema derivation (#5); whether to adapt sttp-ai or llm4s (#6); which provider comes
  first (#8). Our recommendation since M0: an OpenAI-compatible adapter first (#25), because one adapter reaches
  OpenAI, DeepSeek, Ollama and other compatible servers.
- **The HTTP port** (#7), with the proof that cancelling a run closes the connection.
- **SPI gaps that block real use:** reasoning state on assistant turns (#10), stop reasons (#11), error
  categories and backoff (#12), provider options and capabilities (#13), detailed usage (#14).
- **Operability:** which tool bodies block shutdown (#15).

## Risks carried into M1

- **Provider variety breaks SPI assumptions.** Mitigation: the conformance suite (#9) before a second adapter.
- **Streaming HTTP and cancellation interact badly.** Mitigation: the HTTP-port acceptance test, plus
  `CatsEffectSemanticsSuite` cases for each surprising behaviour.
- **Journal size and sensitivity.** Mitigation: digests instead of commands already avoid quadratic growth;
  redaction and persistence are V1 (#35), and the README warns that journals hold sensitive data.
- **Scope.** The direction discussed after M0 (SIG as a gateway for agent actions, with a server mode) is much
  larger than V0. Mitigation: write it down as a vision with phases, and keep M1 to "usable library".
