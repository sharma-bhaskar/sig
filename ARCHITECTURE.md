# Sig architecture

Status: M0 in progress. Sections 2–3 are implemented (increments 1–2). Sections 4–8 describe the design for
increments 3–9 and will be revised as those land. "Sig" is a working name (see ROADMAP.md). No public
interface is frozen.

## 1. Positioning

Sig is a Typelevel-native runtime for executing LLM agents: inspectable, bounded, cancellable and replayable.
It is not a general-purpose LLM framework. Provider breadth, RAG and integrations stay elsewhere
(llm4s, sttp-ai, provider SDKs) and can plug in through the provider SPI (ADR-0012).

What M0 must prove: an agent run can be modelled as a pure state machine, driven by an effectful interpreter
that owns every resource, enforces budgets, handles cancellation honestly and replays offline without
repeating side effects.

## 2. Observations, commands, events, state and outcomes

Five kinds of value describe a run. Keeping them apart is the core design decision (ADR-0003).

| Kind | Meaning | Produced by | Consumed by | In the journal |
|---|---|---|---|---|
| `Observation` | A fact from outside the machine: a model chunk, a model completion or failure, a tool outcome, an approval, a deadline, a cancel request | Interpreter | Transition function | Yes: the journal is the ordered observations |
| `Command` | An instruction from the machine: call the model, execute a tool, ask for approval, abort in-flight work | Transition function | Interpreter | No: derived, checked during replay |
| `RunEvent` | A public notification for observers (UI, tracing, tests) | Transition function only | Users | No: derived, compared during replay |
| `RunState` | The machine's current state, a plain value | Transition function | Transition function, tooling | No: derived |
| `Outcome` | The terminal result, part of the `Finished` phase | Transition function | Users | No: derived |

The rule: **all non-determinism enters as an Observation.** Model output, tool output, timing, approvals and the
order in which they happened are observations. Everything else is a pure function of the observation sequence.

Every `RunEvent` comes from the transition function, never from the interpreter directly. That makes replay
equality a property of the machine alone.

## 3. Pure state machine (implemented)

```scala
object Machine:
  def initial: RunState
  def transition(spec: AgentSpec, state: RunState, obs: Observation): Transition
  def run(spec: AgentSpec, observations: Seq[Observation]): Trace   // a fold, for tests and replay

final case class Transition(state: RunState, commands: Vector[Command], events: Vector[RunEvent])
```

`AgentSpec` is the static configuration: instructions, tool specs, budget, retry policy. It is passed in, not
stored in the state, so the state stays small and serializable.

Properties the transition function satisfies, each covered by tests:

1. **Pure and total.** No effects, clock, randomness or exceptions. An observation that does not fit the current
   phase finishes the run with `Failed(ProtocolViolation)`; it never throws.
2. **Terminal is absorbing.** Once the phase is `Finished`, no observation produces a command or an event. Late
   tool outcomes are recorded in the state (`lateSettlements`) so an unknown side effect can become known.
3. **Exactly one terminal event.** `RunFinished` is emitted once, by the transition that enters `Finished`.
4. **No call id is sent for execution twice.** A reply with an empty, repeated or already-used call id is
   rejected whole before any tool command; an unknown outcome is never retried automatically. This is not
   exactly-once external execution (ADR-0015).
5. **Command ids are deterministic.** They come from a counter in the state, so replay reproduces them.
6. **Deterministic.** Same spec and same observation sequence give the same transitions. State collections that
   are iterated are ordered; the one set (`knownCallIds`) is used only for membership.
7. **Valid input only, unambiguous transcripts.** The conversation must be non-empty, its call ids non-empty and
   unique, and every tool result must answer an earlier call. No transition ever adds an ambiguous call id.
8. **Completed work is never aborted.** `Abort` names only commands still in flight when the run finishes, and
   every aborted tool becomes `Unknown(AbortedInFlight)`.
9. **The terminal outcome is immutable.** After the finish, only settlement accounting can change. The
   transcript is a record of what happened and may end with unanswered tool calls; a provider-compatible
   projection for continuation is separate and deferred (ADR-0017).
10. **Budgets hold.** No emitted command exceeds an enforceable budget (section 7).
11. **Nothing unapproved runs.** A tool with policy `Deny` never gets `ExecuteTool`; a tool with policy
    `RequireApproval` gets it only in the transition that applies an approval of the exact call its
    `RequestApproval` named, at most once; a denied call never runs (section 11).

### 3.1 Phases and transitions

```text
NotStarted
  ├─ Started(valid input) ──────────────────► AwaitingModel(attempt 1) + CallModel   (if budgets allow)
  └─ Started(invalid input) ────────────────► Finished(Failed(InvalidInput))
                                              (empty, ambiguous call ids, or an orphan tool result)
AwaitingModel(cmd, attempt, inputEstimate, partial)
  ├─ ModelChunk(cmd, Text | ToolCall) ──────► same phase, chunk appended + TextDelta / ToolCallReceived event
  ├─ ModelCompleted(cmd), ambiguous ids ───► rejected whole; retry as a failed attempt, or
  │                                           Finished(Failed(InvalidModelReply))
  ├─ ModelCompleted(cmd), no tool calls ────► Finished(Succeeded(text))
  ├─ ModelCompleted(cmd), tool calls ───────► batch decided per call, in order:
  │                                             unknown tool → error result
  │                                             Deny → Denied result (or halt, below)
  │                                             RequireApproval → RequestApproval
  │                                             Auto → ExecuteTool
  │                                           then: a Deny with halt policy → Finished(Stopped(ToolDenied));
  │                                           runnable calls over the tool budget → Finished(Stopped(
  │                                           BudgetExhausted(ToolCalls))); both before any command is issued
  ├─ ModelFailed(cmd, retryable) ───────────► AwaitingModel(attempt + 1) + CallModel, while attempts remain
  └─ ModelFailed(cmd, fatal or exhausted) ──► Finished(Failed(ModelFailure))
AwaitingTools(batch: Executing | AwaitingApproval | Answered, in call order)
  ├─ ApprovalDecided(a, exact call, Approved) ► entry Executing + ExecuteTool
  ├─ ApprovalDecided(a, exact call, Denied) ─► Denied result; or, with halt policy,
  │                                           Finished(Stopped(ToolDenied)) + Abort(other pending)
  ├─ ToolFinished(cmd, Succeeded | Failed) ─► record result
  ├─ ToolFinished(cmd, Unknown), report ───► structured OutcomeUnknown result; continue
  ├─ ToolFinished(cmd, Unknown), halt ─────► Finished(Stopped(UnknownToolOutcome)) + Abort(other pending)
  │                                           (halt: always for side effects, optional for read-only)
  └─ when nothing is Executing or AwaitingApproval: results to transcript in call order,
                                              AwaitingModel + CallModel (if budgets allow)
any non-terminal phase
  ├─ ApprovalDecided that matches no pending request, or names another call, or repeats a decision
  │                                         ► unchanged + ApprovalIgnored; authorizes nothing
  ├─ ToolFinished(cmd) for an unknown outcome► same phase; recorded once as a late settlement + ToolSettledLate
  ├─ DeadlineReached ───────────────────────► Finished(Stopped(BudgetExhausted(WallTime))) + Abort(in-flight)
  ├─ CancelRequested(source) ───────────────► Finished(Cancelled(source)) + Abort(in-flight)
  └─ anything else ─────────────────────────► Finished(Failed(ProtocolViolation)) + Abort(in-flight)
Finished(outcome, aborted)
  └─ any observation ───────────────────────► outcome frozen, no commands or events; a late ToolFinished for
                                              an unknown outcome is recorded once in lateSettlements
```

"If budgets allow": otherwise `Finished(Stopped(BudgetExhausted(ModelCalls | TotalTokens)))` with nothing in
flight. In-flight work aborted at the finish is model calls, tool executions (each becomes
`Unknown(AbortedInFlight)`) and approval requests (nothing ran, so nothing is unknown).

## 4. Effectful interpreter (design, increments 5–8)

The interpreter performs commands and turns results into observations. Two ship in M0:

- **LiveInterpreter** calls the `ChatModel`, runs tools, asks the `Approver`, runs the deadline timer.
- **ReplayInterpreter** performs nothing: it feeds recorded observations and checks each command against the
  recording (section 8).

### 4.1 The sequencer defines observed order

All observation sources (the model-stream fiber, tool fibers, approval fibers, the deadline timer, cancel
requests) send observations to **one sequencer**. The sequencer assigns each a sequence number, appends it to
the journal, and only then applies `transition`. "Observed order" is defined as the order the sequencer accepts
observations; the journal and the machine see exactly that order.

This preserves, in one total order: each streaming chunk (chunks are individual observations, not one bundled
reply), parallel tool completions, and cancellation or deadline signals relative to both.

### 4.2 Run termination is separate from event delivery

A run's outcome is decided by the machine and stored in the run's handle and journal. Delivering events to a
consumer is best effort and may stop at any point; a consumer that disconnects cannot receive the cancellation
event its own disconnect caused.

```scala
// illustrative
def start(input): Resource[F, RunHandle[F]]
trait RunHandle[F[_]]:
  def events: Stream[F, RunEvent]   // a subscription; may end early
  def result: F[RunResult]          // outcome, transcript, ledger, journal: always completed
def run(input): Stream[F, RunEvent] = Stream.resource(start(input)).flatMap(_.events)
```

With `run`, closing the stream closes the handle, which cancels the run; the outcome `Cancelled(ConsumerGone)`
is recorded in the journal and `result`, but no event reaches the departed consumer.

### 4.3 No deadlock on a full event channel

The event channel is bounded, so a slow consumer backpressures the run. Termination must never depend on that
channel having space:

- Cancel and deadline signals reach the sequencer through a control path (a `Deferred`) that the sequencer
  races against its input queue, so they are accepted even when the input queue is full.
- Publishing events is raced against the control path. If a control signal wins, the sequencer stops
  publishing; events stay in the journal-derived trace.
- Finalizers never publish events. They cancel work, complete `result`, and close the channel.
- Tests: a consumer that never pulls, combined with a deadline, still finishes within the deadline plus
  `cancelGrace`, and `result` completes.

## 5. Ownership and lifecycle

Every resource has one owner, and every owner is a `Resource` or an FS2 scope. A Cats Effect fiber belongs to
the `Supervisor` that started it; it cannot be moved to another supervisor later. The design follows from that.

| Resource | Owner | Released when |
|---|---|---|
| HTTP client pool (M1+) | `SigRuntime` | Application shutdown |
| Tool fibers | `SigRuntime`'s supervisor, started there from the beginning; the run holds only the fiber handle | Tool finishes; or the run's finalizer cancels it and waits up to `cancelGrace` |
| Cancel-waiting fibers for abandoned tools | `SigRuntime`'s supervisor | The tool finally finishes; or runtime shutdown |
| Run (sequencer, deadline timer, model stream fiber, event channel) | `RunHandle` resource | Run finishes, or the handle is released |
| Provider response stream | The model-call fiber | Response complete, error, or the fiber is cancelled |

Why tool fibers start in the runtime supervisor: if they started in a run-scoped supervisor, closing the run
scope would block on any tool that cannot be cancelled, and the run could not finish within `cancelGrace`.
Starting them in the longer-lived supervisor lets the run stop waiting while the fiber stays owned. Increment 8
begins with focused tests of these Cats Effect semantics before relying on them.

Runtime shutdown releases its supervisor, which cancels its fibers and waits for them. A tool stuck in an
uncancelable region therefore delays shutdown; this is documented as a risk, not hidden.

## 6. Cancellation and timeouts: what is and is not guaranteed

Neither cancellation nor a timeout can stop code that is uncancelable or does not cooperate (`IO.blocking`,
`uncancelable` regions, native calls). Sig guarantees only what it controls (ADR-0005):

**Guaranteed by Sig**

1. After a cancel or deadline observation, the machine issues no new work, only `Abort` for in-flight commands.
2. Sig-owned resources are finalized: model streams cancelled, timers stopped, the channel closed.
3. Every in-flight tool fiber receives cancellation.
4. Sig stops waiting for a cooperative tool after `cancelGrace` (default 5 s), and the run finishes.
5. A per-tool timeout stops Sig waiting; it does not stop the tool. The result is `Unknown(TimedOut)`.

**Depends on the tool**

- A cooperative tool (`IO.sleep`, http4s calls, `IO.interruptible`) stops promptly when cancelled.
- A non-cooperative tool keeps running after Sig stops waiting. Its outcome is `Unknown(Abandoned)` or
  `Unknown(TimedOut)`; if it later finishes, that is recorded as a late settlement.
- An `Uninterruptible` tool is never started after cancellation is requested and is awaited if running, so the
  run's end is bounded only by that tool's own behaviour.

Implementation note: Cats Effect `timeout` and `fiber.cancel` both wait for an uncancelable region to finish,
so Sig must race `join` against a timer and start the cancellation in the background, not call them directly.

## 7. Budgets: estimates, observations and enforceable limits (increment 3, implemented)

| Quantity | Source | Trust | Used for |
|---|---|---|---|
| Estimate | `TokenEstimate` in the machine (deterministic heuristic) | Approximate | Deciding whether to start a call; standing in for a missing report |
| Observed usage | `usage` reported by the provider | Authoritative when present; missing if cancelled or omitted | Ledger, reporting |
| Enforceable limit | The user's `Budget` | Exact for counts, bounded for time, best effort for tokens | Stopping the run |

| Limit | Enforcement | Guarantee |
|---|---|---|
| `maxModelCalls` | Machine refuses `CallModel`; **every invocation counts, including retries** | Exact |
| `maxToolCalls` | Machine refuses a batch that does not fit, all or nothing | Exact |
| `maxConcurrentTools` | Semaphore in the interpreter | Exact |
| `deadline` | Timer sends `DeadlineReached` | The run finishes within deadline + `cancelGrace`; tools may outlive it (section 6) |
| `maxOutputTokensPerCall` | `CallModel.maxOutputTokens`, passed to the provider | Enforced by the provider |
| `maxTotalTokens` | Refuse a call unless counted + input estimate leaves room; cap its output at the room | Best effort; overshoot bounded by the input estimate's error, visible in the ledger |
| Cost | Observed usage × price table | Reporting only |

Ledger entries are `Observed(usage)` or `Estimated(usage)`; a missing report becomes an estimate, so it still
counts, and stays labelled as one. Budget invariants, checked by property tests over random budgets:

1. `modelCalls <= maxModelCalls` and `toolCalls <= maxToolCalls` after every transition.
2. Every `CallModel` has `maxOutputTokens >= 1`, no more than the per-call limit, and
   `tokensCounted + inputEstimate + maxOutputTokens <= maxTotalTokens` when it is issued.
3. A run stopped by a budget issues no further `CallModel` or `ExecuteTool`, and is stopped only when the limit
   really leaves no room.

## 8. Deterministic replay (increment 9)

**Definition.** Replay feeds a journal's observations, in recorded order, to the same machine through the
ReplayInterpreter. It succeeds when every command the machine issues matches the command the next recorded
observation answers, and the resulting events and outcome equal the recorded ones.

**Recorded:** every observation, with sequence number, timestamp and the command id it answers: each model chunk,
model completion and usage, model failures, tool outcomes (including `Unknown`), approvals, deadline and cancel
signals, and late settlements. Order is the sequencer's order (section 4.1).

**Never done during replay:** call a model, run a tool body, ask a human, read the real clock. Unknown outcomes
stay unknown; replay does not re-execute a side effect to find out.

**Divergence:** a different command than recorded stops replay with `ReplayDivergence(seq, expected, actual)`.
The journal header records the machine version and an agent-spec hash.

## 9. Modules

| Module | Contents | Depends on |
|---|---|---|
| `sig-core` | `sig.model`, `sig.machine`: the data model and the pure machine | Circe only |
| `sig-runtime` | `sig.runtime`: the provider SPI (`ChatModel[F]`), typed tools (`Tool[F, In, Out]`), and from increment 6 the interpreter | core, Cats Effect, FS2 |
| `sig-testkit` | `sig.testkit`: `ScriptedModel` and other offline test support; its test sources hold the runtime's end-to-end tests | runtime |
| `sig-examples` | Runnable examples, unpublished | all |

The pure machine never depends on Cats Effect, so it stays usable and testable on its own.

**Provider SPI (increment 5).** `ChatModel[F].stream(ModelCall)` returns `Stream[F, ModelStreamEvent]`: chunks, then
one `Completed(usage)`. The call acquires what it needs inside the stream, so cancelling or dropping the stream
releases it; long-lived resources belong to whoever built the model, as a `Resource`. Known failures are
`ModelCallException(ModelError)`; other exceptions are non-retryable failures; a stream that ends without
`Completed` is a retryable truncation. Providers never retry: retries are the machine's, and count against the
budget. `ModelObservations.of` maps one `CallModel` to its observations.

**Typed tools (increment 5).** `Tool[F, In, Out]` = `ToolSpec` + `Decoder[In]` + semantic validation +
`Encoder[Out]` + body. `prepare(arguments)` decodes and validates without running anything: `Left` is an error
result for the model, `Right` the body, ready to run. The split lets the interpreter tell a requested tool from a
started one. Outcomes: a value is `Succeeded`; `ToolError` is a known, effect-free `Failed`; any other exception is
`Failed` for a read-only tool and `Unknown(FailedDuringExecution)` for a side-effecting one (ADR-0015).

## 10. Security

- Model output is untrusted. Tool arguments are decoded into the tool's input type before anything runs.
- Tool names requested by the model are checked against the spec in the pure machine; an unknown tool is never
  executed.
- Policies and budgets are enforced in the pure machine, so they are property-tested.
- Credentials (M1+) are an opaque `Secret` type, redacted, with no encoder.
- Journals contain prompts and tool outputs and are sensitive; redaction comes before any persistence.

## 11. Tool policies and approval (increment 4, implemented)

Each tool has a `ToolPolicy`: `Auto`, `RequireApproval` or `Deny`. `ToolSpec.readOnly` defaults to `Auto`,
`ToolSpec.sideEffecting` to `RequireApproval`. The spec's `DenialPolicy` decides what a denial does:
`ReportToModel` (default) answers the call with a structured `Denied(reason)` result; `Halt` stops the run with
`Stopped(ToolDenied(call, reason))`.

Approval semantics, all in the pure machine:

- **Correlation.** `RequestApproval(a, call)` names a command id and the exact call: id, tool and arguments.
  `ApprovalDecided(a, call', decision)` is applied only if `a` is awaiting a decision **and** `call' == call`. The
  call that then runs is the requested one, so an approval cannot be redirected to different arguments.
- **Finality.** The first applied decision for a request is final and recorded in `RunState.approvals`.
- **Duplicate, stale, unexpected.** A decision for a request already decided, for an id that is not a pending
  request, or naming a different call is ignored: state unchanged, no commands, one `ApprovalIgnored` event.
  Not a protocol violation: approvals come from people and external systems, and a repeated click must not
  fail a run. After the finish, decisions are ignored silently, like everything else.
- **Mixed batches.** Auto calls start at once while approval-required calls wait; denied and unknown calls are
  answered at once. The batch completes when nothing is executing or awaiting approval, and results reach the
  model in call order.
- **Halting.** A policy `Deny` with `Halt` stops the run before any command of its batch is issued. An approver's
  denial with `Halt` stops the run and aborts the rest of the batch.
- **Cancellation and deadlines.** Pending approval requests are in-flight work: they are named in `Abort` and
  listed in `Finished.aborted`. Nothing ran, so they are not unknown outcomes.
- **Budgets.** Approval-required calls count towards the batch's all-or-nothing tool-budget check; `toolCalls`
  grows only when `ExecuteTool` is issued.

Property tests over specs with random policies check invariant 11 against adversarial approvers (tampered
arguments, swapped requests, duplicates, stale and random decisions).

### 11.1 The interpreter-level approval test (increment 6)


The scripted model must request the write tool before the test can assert it was denied:

```scala
test("a refund needing approval is denied and never executed") {
  for
    calls  <- Ref[IO].of(0)
    refund  = Tool.write[IO, Refund, Receipt]("refund", "Refund an order")(_ => calls.update(_ + 1) *> receipt)
    model   = ScriptedModel[IO](
                Reply.toolCall("refund", Json.obj("orderId" -> "A-17".asJson, "cents" -> 1999.asJson)),
                Reply.text("I could not issue the refund without approval.")
              )
    result <- Agent(model).tools(refund).runToEnd(conversation, Approver.denyAll)
    n      <- calls.get
  yield
    assert(result.events.exists:
      case RunEvent.ToolDenied(_, ToolName("refund")) => true
      case _                                          => false)
    assertEquals(n, 0)                         // the tool body never ran
    assertEquals(result.outcome, Outcome.Succeeded("I could not issue the refund without approval."))
    model.assertExhausted                      // the script was fully consumed
}
```
