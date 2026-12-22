# SIG architecture

Status: M0 in progress. Sections 2–3 are implemented (increments 1–2). Sections 4–8 describe the design for
increments 3–9 and will be revised as those land. SIG stands for Scala Intelligence Gateway; the Maven group id
and domain are not final (see ROADMAP.md). No public interface is frozen.

## 1. Positioning

SIG (Scala Intelligence Gateway) is a model-agnostic, type-safe AI agent framework and execution runtime for
Scala, built on Cats Effect and FS2. Its differentiation is the execution model: typed tools, controlled
execution, honest cancellation and deterministic replay, independent of the model provider. Developers bring
the model they prefer through the provider SPI (`ChatModel`); docs/MODEL_INTEGRATION.md reviews the target
providers against it. Despite the name, SIG is not an API gateway or proxy, and RAG and other integrations
stay out of scope (existing libraries such as llm4s and sttp-ai can plug in through the SPI, ADR-0012).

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
   unique, and every tool call answered immediately after its assistant message, once, in call order and under
   its tool name, with no other tool results (the shape Sig itself produces, and providers require). No
   transition ever adds an ambiguous call id.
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
  │                                             Auto → ExecuteTool while a slot is free, else Queued
  │                                           then: a Deny with halt policy → Finished(Stopped(ToolDenied));
  │                                           runnable calls over the tool budget → Finished(Stopped(
  │                                           BudgetExhausted(ToolCalls))); both before any command is issued
  ├─ ModelFailed(cmd, retryable) ───────────► AwaitingModel(attempt + 1) + CallModel, while attempts remain
  └─ ModelFailed(cmd, fatal or exhausted) ──► Finished(Failed(ModelFailure))
AwaitingTools(batch: Queued | Executing | AwaitingApproval | Answered, in call order)
  ├─ ApprovalDecided(a, exact call, Approved) ► entry Queued (then slots are filled, below)
  ├─ ApprovalDecided(a, exact call, Denied) ─► Denied result; or, with halt policy,
  │                                           Finished(Stopped(ToolDenied)) + Abort(other pending)
  ├─ ApprovalUnavailable(a, exact call) ────► ApprovalUnavailable result (not a denial; nothing runs); or,
  │                                           with halt policy, Finished(Stopped(ApprovalUnavailable))
  ├─ ToolPreparationFailed(cmd), unstarted ─► error result; the body never ran (not an execution outcome)
  ├─ ToolStarted(cmd), requested tool ─────► marked started, Execution(Running) + ToolExecutionStarted
  ├─ ToolTimedOut(cmd), running tool ──────► Execution CancelRequested(TimedOut) + ToolCancellationRequested
  ├─ ToolAbandoned(cmd), cancel requested ─► Execution Abandoned; answered Unknown(Abandoned) (report or halt,
  │                                           as for any unknown outcome) + ToolAbandoned; slot still held
  ├─ ToolFinished(cmd, Succeeded | Failed),
  │  started tool only ─────────────────────► record result
  ├─ ToolFinished(cmd, Unknown), report ───► structured OutcomeUnknown result; continue
  ├─ ToolFinished(cmd, Unknown), halt ─────► Finished(Stopped(UnknownToolOutcome)) + Abort(other pending)
  │                                           (halt: always for side effects, optional for read-only)
  ├─ after every change: Queued entries, in call order, get ExecuteTool while fewer than
  │                       maxConcurrentTools are Executing or abandoned-and-running (a slot is held until
  │                       the body terminates, even after its answer was given)
  └─ when every entry is Answered: results to transcript in call order,
                                              AwaitingModel + CallModel (if budgets allow)
any non-terminal phase
  ├─ ApprovalDecided that matches no pending request, or names another call, or repeats a decision
  │                                         ► unchanged + ApprovalIgnored; authorizes nothing
  ├─ ToolFinished(cmd) for an abandoned execution
  │                                         ► same phase; Terminated (a late settlement if the outcome is
  │                                           known) + ToolTerminated; the freed slot is filled
  ├─ impossible execution transitions ──────► Finished(Failed(ProtocolViolation)): a ToolFinished for a tool
  │                                           that never started, a ToolStarted after a preparation failure
  │                                           or a second start, a preparation failure after the start
  ├─ DeadlineReached ───────────────────────► Finished(Stopped(BudgetExhausted(WallTime))) + Abort(in-flight)
  ├─ CancelRequested(source) ───────────────► Finished(Cancelled(source)) + Abort(in-flight)
  └─ anything else ─────────────────────────► Finished(Failed(ProtocolViolation)) + Abort(in-flight)
Finished(outcome, aborted)
  └─ any observation ───────────────────────► outcome frozen, no commands or events. Recorded only:
                                              ToolAbandoned (cancel requested → Abandoned) and ToolFinished
                                              (→ Terminated; a known outcome for a pending unknown is a
                                              LateSettlement). The finish marks Running executions
                                              CancelRequested(AbortedInFlight)
```

"If budgets allow": otherwise `Finished(Stopped(BudgetExhausted(ModelCalls | TotalTokens)))` with nothing in
flight. In-flight work aborted at the finish is model calls, tool executions and approval requests. Only a tool whose
start the machine accepted becomes `Unknown(AbortedInFlight)`; a requested tool that never started, and an
approval request, ran nothing and leave nothing unknown. A `Queued` call was never issued: it is not aborted and
never runs.

## 4. Effectful interpreter (increments 6–8: implemented, with bounded parallel tools and abandonment)

The interpreter performs the machine's commands and feeds their results back as observations. M0 ships the
**live interpreter** (`sig.runtime.Interpreter`, used through `SigRuntime`); the **replay interpreter**, which feeds
recorded observations and checks commands against them, is increment 9.

```text
                    ┌────────────────────── control path (Deferred) ──────────────────────┐
  cancel() ─────────┤  first of: Cancel(source) | Deadline | Crash(error)                  │
  deadline timer ───┤                                                                     ▼
  worker errors ────┘                                               ┌──────────────────────────────┐
                                                                    │ Sequencer (one fiber)        │
  model fiber ── chunks, completion ──┐                             │  owns RunState               │
  tool launchers ─ start request,     ├─► bounded input queue ─────►│  journal → transition →      │
   (≤ maxConcurrentTools) ToolFinished │                            │  dispatch → publish          │
  approval worker ── ApprovalDecided ─┘                             └──────┬──────────────┬────────┘
                                                        commands           │              │ events
        CallModel → model fiber · ExecuteTool → launcher ·    ◄────────────┘              ▼
        RequestApproval → approval queue · Abort → teardown              bounded event channel → consumer
```

### 4.1 The sequencer defines observed order

One fiber, the sequencer, is the only code that calls `Machine.transition` and the only holder of `RunState`
(single ownership by construction: the state is a local of its loop, not a shared `Ref`). For each input it:
assigns the next sequence number and journals the observation; applies the transition; dispatches the commands;
publishes the events. "Observed order" is the order the sequencer accepts inputs; the journal, the machine and
the event stream all see exactly that order. Each streaming chunk is its own observation.

Workers never touch the state. They send observations through a bounded input queue:

| Worker | Performs | Reports |
|---|---|---|
| Model fiber (one per `CallModel`) | `ChatModel.stream` via `ModelObservations` | chunks, then `ModelCompleted` or `ModelFailed` |
| Tool launcher (one per `ExecuteTool`) | prepares the call, takes a runtime permit, asks to start, runs the body in the runtime supervisor, applies the tool's timeout and grace period | `ToolPreparationFailed`, or a start request then `ToolFinished`; on a timeout `ToolTimedOut`, then `ToolFinished` or `ToolAbandoned` and later `ToolFinished` |
| Approval worker | `RequestApproval`, one at a time | `ApprovalDecided`, or `ApprovalUnavailable` if the approver fails; the requested call attached |
| Deadline timer | sleeps for `budget.deadline` | the control path |

Correlation: every observation names the command it answers; the machine rejects anything that does not match
an outstanding command (section 3.1), and approval decisions carry the exact requested call.

**Memory.** The bounded queues bound only what is waiting between fibers. They do not bound a run's memory:
the in-memory journal, the trace's commands and events, and the transcript grow with every observation (each
streamed chunk is one), for as long as the run lasts. Budgets (model calls, tool calls, tokens, the deadline)
limit that growth indirectly; nothing caps it directly. A long streaming run holds its whole journal until
`result` is dropped. Durable, incremental journals are M1 (ADR-0010); until then, size budgets with this in
mind.

### 4.2 Run termination is separate from event delivery

A run's outcome is decided by the machine and stored in its `RunResult` (trace and journal). Delivering events
to a consumer is best effort (ADR-0016).

```scala
final class SigRuntime[F[_]]:
  def start(agent: Agent[F], input: Vector[Message]): Resource[F, RunHandle[F]]
  def run(agent: Agent[F], input: Vector[Message]): Stream[F, RunEvent]   // closing it cancels the run
  def runToEnd(agent: Agent[F], input: Vector[Message]): F[RunResult]
trait RunHandle[F[_]]:
  def events: Stream[F, RunEvent]   // single consumer; may end early
  def result: F[RunResult]          // completes on every exit path
  def cancel: F[Unit]
```

Releasing the handle while the run is active signals `Cancelled(ConsumerGone)` and waits for the run to finish;
the outcome is recorded although no event reaches the departed consumer.

**Single consumer.** `events` may be consumed once per run. A second subscription fails with
`IllegalStateException` instead of silently splitting events between two consumers; the first is unaffected. To
fan out, consume once and broadcast (for example with `fs2.concurrent.Topic`), or read `result.events`.

### 4.3 No deadlock on a full event channel

Both buffers are bounded (`RuntimeConfig`: events 256, inputs 64). A slow consumer backpressures the sequencer,
which backpressures the workers and, through the model fiber, the provider stream. Termination never depends on
buffer space:

- Cancel, deadline and interpreter errors complete a `Deferred` (the control path). The sequencer checks it
  before reading input and races it against the input queue.
- Publishing waits for channel space only while the control path is empty, and that wait is raced against it.
  After a control signal, events are offered without waiting; the first that does not fit stops delivery for
  good, so a consumer sees a prefix of the events, never a gap.
- Teardown never publishes. It stops the workers, the model call and the running tool, closes the channel and
  completes the result.

### 4.4 Commands issued versus effects started

`ExecuteTool` means "may run", not "is running". Before running a body, the tool's launcher:

1. decodes and validates the arguments (`Tool.prepare`). A failure is reported as `ToolPreparationFailed`, a
   separate observation from any execution outcome, and the body never runs;
2. sends a start request; the sequencer journals `ToolStarted(cmd)` and replies whether the machine accepted it;
3. runs the body only on a positive reply.

**The boundary.** The execution-start boundary is the sequencer's acceptance of `ToolStarted(cmd)`, which is a
journal entry. Because the sequencer accepts inputs one at a time, every cancel, deadline or finish is
unambiguously before or after it:

| The run finished... | The body | The machine records |
|---|---|---|
| before the start was accepted (the start request is answered "no", or never read) | never runs | not started; nothing unknown |
| after the start was accepted | may have run | `Unknown(AbortedInFlight)` |

The second row over-approximates: between the reply and the body being supervised, a cancel can still prevent
the body from running, and the record then shows an unknown outcome for a body that did not run. The reverse
can never happen: no body runs without an accepted start. `StartBoundarySuite` places a cancel on each side of
the boundary, and a randomized test checks soundness over 40 schedules. `ModelCallRequested`,
`ToolExecutionRequested` and `ApprovalRequested` events mean issued; `ToolExecutionStarted` means started.

### 4.5 Bounded parallel tools and per-tool timeouts (increment 7)

The concurrency bound is decided in the pure machine, not by a semaphore in the interpreter. In a batch, an
allowed call (automatic, or once approved) is sent with `ExecuteTool` only while fewer than
`maxConcurrentTools` are executing; the rest wait as `Queued` and are sent in the model's call order as slots
free. So the bound is a property of the commands themselves, checked by property tests, and replay reproduces
exactly which calls ran when.

- **Slot release.** A slot is freed only by the tool's own `ToolFinished` or `ToolPreparationFailed`, and the
  launcher reports `ToolFinished` only once the body has stopped. The interpreter also counts running bodies
  and fails (`InterpreterFailure`) if the machine's bound were ever exceeded.
- **Completion order** is whatever order the sequencer accepts `ToolFinished`s: the journal records it.
  **Conversation order** is the model's: the batch's results reach the transcript in call order, each matched
  by command id, whatever order they finished in.
- **Approvals** are unchanged: an approval-required call becomes `Queued` only on an applied approval of that
  exact call. Denied and unavailable calls are answered without running.
- **Terminal decisions.** When the run finishes, no queued call is ever sent, in-flight launchers learn it
  through the start reply, and teardown cancels running bodies.
- **Timeouts** (`Tool.withTimeout`). When the timeout elapses the launcher reports `ToolTimedOut`, asks the
  body to stop, and waits up to `cancelGrace`. If the body stops, its outcome is reported (`Unknown(TimedOut)`
  if it was cancelled; its real outcome if it finished anyway). If not, it is reported abandoned: the model
  gets `Unknown(Abandoned)`, the slot stays held, and the body's eventual termination frees it (section 6).
  An unknown side effect halts the run under the default policy and is never retried.

### 4.6 Failures

- Provider errors, tool errors and argument errors are observations, not interpreter failures. An approver
  that fails gives `ApprovalUnavailable`, recorded apart from a denial (event, result content, stop reason);
  both prevent the call from running.
- If the interpreter itself fails (an internal error, or the run is cancelled from outside its control path),
  teardown still runs and `result` fails with `InterpreterFailure(partial, journal, unresolved, cause)`. No
  outcome is invented. `unresolved` lists every tool whose effect may have happened and whose outcome is not
  known: those the machine accepted as started and that had not finished, plus unknown outcomes not settled
  since; `unresolvedSideEffects` picks the side-effecting ones. The snapshot it is computed from is updated
  before any command of an observation is dispatched, so a start accepted just before the failure is included.

## 5. Ownership and lifecycle

Every resource has one owner, and every owner is a `Resource` or an FS2 scope. A Cats Effect fiber belongs to
the `Supervisor` that started it; it cannot be moved to another supervisor later. The design follows from that
(ADR-0004).

| Resource | Owner | Released when |
|---|---|---|
| HTTP client pool (M1+) | `SigRuntime`, or the `Resource` that built the `ChatModel` | Application shutdown |
| Tool body fibers | `SigRuntime`'s tool supervisor, started there from the first instant; the run holds only handles, by command id | The body terminates. Sig asks it to stop on a timeout or the run's finish; the runtime's shutdown cancels it and waits for it |
| Runtime body permits (`maxToolBodies`) | `SigRuntime`, shared by all runs | Taken before the start request; released by the body's own finalizer, or by the launcher if the body never started |
| Keeper fibers (one per run finished with abandoned bodies) | `SigRuntime`'s keeper supervisor | Every abandoned body has terminated; or shutdown, after the tool bodies |
| Tool launchers (one per `ExecuteTool`) | The run-scoped supervisor | The tool's termination or abandonment is reported; or the finish stops them |
| Per-call tool resources | The tool body (`Resource.use` inside it) | The call ends or is cancelled |
| Run: sequencer, approval worker, deadline timer, model fiber, queues, event channel | The `RunHandle` resource (a run-scoped supervisor) | The run finishes, or the handle is released |
| Provider response stream | The model fiber (`ChatModel.stream` acquires inside the stream) | Response complete, error, or the fiber is cancelled |
| `RunResult` | The caller | Plain data |

Why tool bodies start in the runtime supervisor: if they started in a run-scoped supervisor, closing the run
scope would block on any tool that cannot be cancelled, and the run could not finish within `cancelGrace`.
Starting them in the longer-lived supervisor lets the run stop waiting while the fiber stays owned.
`CatsEffectSemanticsSuite` pins every Cats Effect behaviour this relies on.

```text
  SigRuntime.resource            acquired ↓                    released ↑ (reverse order)
  ├─ pending settlements         ──────────────────────────────  completes `settled` for keepers stopped early
  ├─ keeper supervisor           ──────────────────────────────  stops keepers (they record what terminated)
  ├─ tool supervisor             ──────────────────────────────  cancels every body, WAITS for each: unbounded
  └─ body permits (Semaphore)
       │
       └─ RunHandle (per run)    run-scoped supervisor: sequencer, launchers, model fiber, approval, timer
            result   completes at the finish (grace periods elapsed)
            settled  completes when no execution of the run is left running (can be never)
```

## 6. Cancellation, finalization and abandonment: what is and is not guaranteed

### 6.1 The execution lifecycle (increment 8)

Each accepted tool start becomes an `Execution` in the run's state (ADR-0018). Its status only moves forward,
and each step is an observation, so the journal and replay record it:

```text
                ToolStarted
                    │
                    ▼
               ┌─────────┐   ToolFinished (outcome)           ┌────────────────────┐
               │ Running │───────────────────────────────────►│ Terminated(outcome)│
               └────┬────┘                                    └────────────────────┘
   ToolTimedOut,    │                                                ▲         ▲
   or the run       ▼                                                │         │
   finishing  ┌──────────────────────┐  ToolFinished (stopped        │         │
              │ CancelRequested(why) │  within cancelGrace) ─────────┘         │
              └──────────┬───────────┘                                         │
                         │ ToolAbandoned (cancelGrace elapsed)                 │
                         ▼                                                     │
              ┌──────────────────────┐  ToolFinished, whenever the body        │
              │ Abandoned(why)       │  actually terminates ───────────────────┘
              └──────────────────────┘  (late; frees the slot; LateSettlement if the outcome is known)
```

- **Requested** is not **completed**: `CancelRequested` means Sig asked; the body may still be running and may
  still have its effect. **Abandoned** means Sig stopped waiting: the operation is presumed live, keeps its
  run-level slot and its runtime permit, and the model has been told `Unknown(Abandoned)`.
- **Terminated** is the only status that frees a slot. Its outcome is the body's: for an abandoned or cancelled
  execution it is recorded, never shown to the model, and never changes the run's outcome.

### 6.2 The run's end and settlement

```text
 time ──────────────────────────────────────────────────────────────────────────────────────────►
  cancel / deadline / final answer
     │  machine finishes: outcome fixed; no command, event or tool start from here (RunFinished published)
     │  interpreter: stop launchers, model stream, approval, timer; refuse queued start requests
     │  ask each running cooperative body to stop  ── waits ≤ cancelGrace ──┐
     │  (uninterruptible bodies: no cancel, wait without a bound)          │
     │                                                                      ▼
     │                                     record Terminated / Abandoned;  `result` completes
     │                                                                      │
     │                       keeper (runtime-owned): each abandoned body ───┼── terminates ──► record
     │                                                                      │   (accounting only)
     │                                                                      ▼
     │                                                     no execution left running: `settled` completes
```

After the finish the machine only records: `ToolAbandoned` and `ToolFinished` update executions and the
settlement record. The phase, transcript, outcome, commands and events do not change, and nothing restarts
the run (property-tested, and end to end in `CancellationSuite`).

### 6.3 Guarantees and non-guarantees

Neither cancellation nor a timeout can stop code that is uncancelable or does not cooperate (`IO.blocking`,
`uncancelable` regions, native calls, busy loops). Sig guarantees only what it controls (ADR-0005):

**Guaranteed by Sig**

1. After a cancel or deadline observation, the machine issues no new work, only `Abort` for in-flight
   commands; no queued call is sent and no tool body starts, even one already waiting for a permit.
2. Sig-owned resources are finalized: model streams cancelled, timers stopped, the event channel closed, also
   when nobody reads the events.
3. Every running cooperative body is asked to stop. One that stops runs its own finalizers.
4. `result` completes no later than the finish plus `cancelGrace`, unless an `Uninterruptible` tool is
   running (it is always waited for).
5. A body Sig stopped waiting for keeps its slot and its runtime permit until it terminates. Abandoned bodies
   cannot exceed `maxConcurrentTools` within a run or `maxToolBodies` across runs.
6. A late termination is recorded, never replaces the run's outcome, and never triggers a retry or a restart.
   An unknown side effect is never automatically retried.

**Not guaranteed, and not promised**

- Sig cannot forcibly interrupt arbitrary code. Blocking, uncancelable or native code runs to its own end;
  `IO.interruptible` is interrupted only if that code honours thread interruption.
- A finished run does not mean its operations finished. Only `settled` says that, and it may never complete.
- **Shutdown is not bounded.** `SigRuntime`'s release cancels every body and waits for each to terminate; a
  body that never terminates makes shutdown never return. Sig does not walk away from fibers it owns.
- A cancelled or abandoned side effect may have happened, partly or fully. Sig records `Unknown`; deciding what
  happened is the application's reconciliation (ADR-0015).
- A body that ignored cancellation still holds its permit: a runtime can be starved by such bodies. New calls
  then wait (and may hit their run's deadline) rather than exceed the limit.

**Depends on the tool**

- A cooperative tool (`IO.sleep`, http4s calls, `IO.interruptible`) stops promptly when cancelled.
- An `Uninterruptible` tool is never cancelled and cannot have a timeout; the run's end waits for it.

Implementation note: Cats Effect `timeout`, `fiber.cancel`, and even `race(fiber.cancel, timer)` all wait for
an uncancelable region to finish. Sig starts the cancellation in its own fiber and races the body's own
termination signal against the grace timer.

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

## 8. Deterministic replay (increment 9, implemented)

**Definition.** `Replay.run(spec, journal)` feeds a journal's observations, in recorded order, to the same pure
machine. At every entry it compares the commands the machine issues now with the commands recorded then; it
succeeds with the run's trace (state, commands, events) when they match at every entry.

**The journal** (`Journal`, in `sig-core`): a header with the format version, then one `JournalEntry` per
observation: its sequence number (from 1, the sequencer's order, section 4.1), the wall-clock time it was
accepted (informational, never read by replay), the observation, and `issued`, the digests of the commands the
machine issued in response. A `CommandDigest` is the SHA-256 of the command's canonical JSON (sorted keys).
Digests rather than commands, because each `CallModel` carries the whole conversation: storing it at every
step would make journals grow quadratically.

**Recorded:** every observation the run accepted, including those after the finish (abandonments and late
terminations): each model chunk, completion and usage, model failures, tool starts, timeouts, abandonments and
outcomes (including `Unknown`), approvals, deadline and cancel signals. `RunHandle.result` holds the journal at
the finish; `RunHandle.settled` holds it once every execution has terminated. Both replay.

**Never done during replay:** call a model, run a tool body, ask an approver, read a clock, generate an id.
Replay is a pure function of the spec and the journal; none of these is reachable from it. Unknown outcomes
stay unknown; replay never re-executes a side effect to find out.

**Failures** (`ReplayError`):

- `Divergence(sequence, observation, expected, actual)`: at the first entry where the machine now issues
  different commands. A changed agent diverges at the first command it affects: tool specs, policies and
  instructions travel in every `CallModel`, so changing them diverges at the first entry; a budget or retry
  change diverges only where it first matters, or never.
- `OutOfSequence(expected, found)`: an entry is missing or out of place.
- `UnsupportedFormat(found, supported)`: a journal format this version does not read.

A changed agent whose commands do not change (for example a larger budget that the run never reached)
replays successfully: replay checks behaviour, not configuration.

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
