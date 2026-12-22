/*
 * Copyright 2026 Sig contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package sig

import io.circe.Json
import sig.Fixtures.*
import sig.machine.*
import sig.machine.Observation.*
import sig.model.*

/** Example-based tests: one per transition in ARCHITECTURE.md section 3.1, plus invalid transitions. */
class TransitionSuite extends munit.FunSuite:

  private val usage = Usage(120, 30)

  test("a text reply streams deltas and succeeds with the concatenated text"):
    val trace = Machine.run(
      spec,
      Vector(
        Started(hello),
        ModelChunkReceived(cmd(1), ModelChunk.Text("It ships ")),
        ModelChunkReceived(cmd(1), ModelChunk.Text("today.")),
        ModelCompleted(cmd(1), Some(usage))
      )
    )
    assertEquals(trace.state.outcome, Some(Outcome.Succeeded("It ships today.")))
    assertEquals(
      trace.events,
      Vector(
        RunEvent.RunStarted(1),
        RunEvent.ModelCallRequested(cmd(1), step = 1, attempt = 1),
        RunEvent.TextDelta(cmd(1), "It ships "),
        RunEvent.TextDelta(cmd(1), "today."),
        RunEvent.ModelCallCompleted(cmd(1), UsageReport.Observed(usage)),
        RunEvent.RunFinished(Outcome.Succeeded("It ships today."))
      )
    )
    assertEquals(
      trace.commands,
      Vector(Command.CallModel(cmd(1), request(hello), attempt = 1, maxOutputTokens = None))
    )
    assertEquals(trace.state.transcript.last, Message.Assistant("It ships today.", Vector.empty))
    assertEquals(trace.state.ledger, Vector(LedgerEntry(cmd(1), UsageReport.Observed(usage))))

  test("missing usage is recorded as Sig's estimate, marked as an estimate, never as zero"):
    val trace = Machine.run(
      spec,
      Vector(
        Started(hello),
        ModelChunkReceived(cmd(1), ModelChunk.Text("It ships today.")),
        ModelCompleted(cmd(1), None)
      )
    )
    val expected = estimated(hello, PartialReply("It ships today.", Vector.empty))
    assertEquals(trace.state.ledger, Vector(LedgerEntry(cmd(1), expected)))
    assert(expected.counted.inputTokens > 0 && expected.counted.outputTokens > 0)

  test("an empty conversation fails as invalid input without calling the model"):
    val trace = Machine.run(spec, Vector(Started(Vector.empty)))
    assertEquals(
      trace.state.outcome,
      Some(Outcome.Failed(RunError.InvalidInput("the conversation is empty")))
    )
    assertEquals(trace.commands, Vector.empty)

  test("a tool result that answers no earlier tool call is invalid input"):
    val input =
      Vector(Message.User("hi"), Message.ToolResult(CallId("x"), search, ToolResultContent.Output(Json.True)))
    assertEquals(
      outcomeOf(Started(input)),
      Some(
        Outcome.Failed(RunError.InvalidInput("tool result for call 'x' does not answer an earlier tool call"))
      )
    )

  test("a history must answer every tool call next, in call order, under its tool name"):
    def call(id: String) = ToolCall(CallId(id), search, Json.obj())
    def result(id: String, name: ToolName = search) =
      Message.ToolResult(CallId(id), name, ToolResultContent.Output(Json.True))
    val asked = Vector(Message.User("hi"), Message.Assistant("", Vector(call("d"), call("q"))))
    def problem(input: Vector[Message]) = outcomeOf(Started(input)).collect {
      case Outcome.Failed(RunError.InvalidInput(detail)) => detail
    }
    assertEquals(
      problem(asked :+ result("q")),
      Some("tool call 'd' must be answered next, in call order, under 'search'")
    )
    assertEquals(problem(asked :+ result("d")), Some("tool call 'q' has no result"))
    assertEquals(problem(asked), Some("tool call 'd' has no result"))
    assertEquals(
      problem(asked ++ Vector(result("d"), result("q", lookup))),
      Some("tool call 'q' must be answered next, in call order, under 'search'")
    )
    assertEquals(problem(asked ++ Vector(result("d"), result("q"), Message.User("thanks"))), None)

  test("a conversation with ambiguous tool call ids is invalid input"):
    val dup = Vector(
      Message.User("hi"),
      Message.Assistant("", Vector(call("a", search), call("a", lookup)))
    )
    assertEquals(
      outcomeOf(Started(dup)),
      Some(
        Outcome.Failed(RunError.InvalidInput("tool call id 'a' is used more than once in the conversation"))
      )
    )
    val empty = Vector(Message.User("hi"), Message.Assistant("", Vector(call("", search))))
    assertEquals(
      outcomeOf(Started(empty)),
      Some(Outcome.Failed(RunError.InvalidInput("a tool call in the conversation has an empty id")))
    )

  test(
    "a conversation that already contains tool calls is accepted, and a reply reusing their ids is rejected"
  ):
    val earlier = call("c1", refund)
    val input = Vector(
      Message.User("refund A-17"),
      Message.Assistant("", Vector(earlier)),
      Message.ToolResult(CallId("c1"), refund, ToolResultContent.Output(Json.True)),
      Message.User("and again?")
    )
    val (state, ts) = steps(
      Started(input),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(earlier)),
      ModelCompleted(cmd(1), None)
    )
    assertEquals(state.toolCalls, 0)
    assertEquals(state.transcript, input)
    assert(
      ts.last.events.contains(
        RunEvent.ModelReplyRejected(
          cmd(1),
          "tool call id 'c1' was already used in this conversation",
          retrying = true
        )
      )
    )

  test("valid tool calls execute; an unknown tool is answered with an error and never executed"):
    val (state, ts) = steps(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", search))),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c2", ToolName("delete_everything")))),
      ModelCompleted(cmd(1), Some(usage))
    )
    assertEquals(ts.last.commands, Vector(Command.ExecuteTool(cmd(2), call("c1", search))))
    assert(ts.last.events.exists {
      case RunEvent.ToolCallRejected(c, reason) => c.id == CallId("c2") && reason.contains("unknown tool")
      case _ => false
    })
    assertEquals(state.toolCalls, 1)
    assert(state.phase.isInstanceOf[Phase.AwaitingTools])

  test("tool results reach the model in call order, whatever order the tools finish in"):
    val (state, ts) = steps(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", search))),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c2", lookup))),
      ModelCompleted(cmd(1), None),
      ToolStarted(cmd(3)),
      ToolFinished(cmd(3), ToolOutcome.Succeeded(Json.fromString("second"))),
      ToolStarted(cmd(2)),
      ToolFinished(cmd(2), ToolOutcome.Failed("timeout talking to search"))
    )
    val results = state.transcript.collect { case r: Message.ToolResult => r }
    assertEquals(
      results,
      Vector(
        Message.ToolResult(CallId("c1"), search, ToolResultContent.Error("timeout talking to search")),
        Message.ToolResult(CallId("c2"), lookup, ToolResultContent.Output(Json.fromString("second")))
      )
    )
    // Events keep the observed completion order.
    val finishedOrder = ts.flatMap(_.events).collect { case RunEvent.ToolFinished(c, _, _) => c }
    assertEquals(finishedOrder, Vector(cmd(3), cmd(2)))
    // The next model call is a new step and sees the full transcript.
    assertEquals(state.step, 2)
    ts.last.commands match
      case Vector(Command.CallModel(id, request, 1, _)) =>
        assertEquals(id, cmd(4))
        assertEquals(request.messages, state.transcript)
      case other => fail(s"expected one CallModel, got $other")

  test("if every requested call is rejected, the model is asked again immediately"):
    val (state, ts) = steps(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", ToolName("nope")))),
      ModelCompleted(cmd(1), None)
    )
    assertEquals(state.toolCalls, 0)
    assert(ts.last.commands.forall(_.isInstanceOf[Command.CallModel]))
    assertEquals(
      state.transcript.last,
      Message.ToolResult(
        CallId("c1"),
        ToolName("nope"),
        ToolResultContent.Error("unknown tool 'nope'; the call was not executed")
      )
    )

  test("a reply with a repeated call id is rejected whole: nothing runs, nothing enters the transcript"):
    val (state, ts) = steps(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.Text("Checking.")),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", search))),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", refund))),
      ModelCompleted(cmd(1), Some(Usage(10, 5)))
    )
    assertEquals(state.transcript, hello)
    assertEquals(state.toolCalls, 0)
    assert(!ts.last.commands.exists(_.isInstanceOf[Command.ExecuteTool]))
    assertEquals(
      ts.last.events.take(2),
      Vector(
        RunEvent.ModelCallCompleted(cmd(1), UsageReport.Observed(Usage(10, 5))),
        RunEvent.ModelReplyRejected(
          cmd(1),
          "tool call id 'c1' appears more than once in one reply",
          retrying = true
        )
      )
    )
    // The rejected reply counts as a failed attempt of the same step, and the retry as another model call.
    assertEquals((state.step, state.modelCalls), (1, 2))
    assertEquals(ts.last.commands.collect { case c: Command.CallModel => c.attempt }, Vector(2))

  test("a reply with an empty call id, or reusing an id from an earlier step, is rejected"):
    val (_, empty) = steps(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("", search))),
      ModelCompleted(cmd(1), None)
    )
    assert(empty.last.events.exists {
      case RunEvent.ModelReplyRejected(_, "a tool call has an empty id", true) => true
      case _ => false
    })
    val (state, reused) = steps(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", search))),
      ModelCompleted(cmd(1), None),
      ToolStarted(cmd(2)),
      ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.True)),
      ModelChunkReceived(cmd(3), ModelChunk.ToolCallChunk(call("c1", refund))),
      ModelCompleted(cmd(3), None)
    )
    val executed = reused.flatMap(_.commands).collect { case Command.ExecuteTool(_, c) => c }
    assertEquals(executed, Vector(call("c1", search)))
    assertEquals(state.toolCalls, 1)

  test("ambiguous replies on every attempt fail the run as an invalid model reply"):
    val dup = Vector(
      ModelChunkReceived(_: CommandId, ModelChunk.ToolCallChunk(call("x", search))),
      ModelChunkReceived(_: CommandId, ModelChunk.ToolCallChunk(call("x", lookup)))
    )
    val obs = Vector(Started(hello)) ++ dup.map(_(cmd(1))) ++ Vector(ModelCompleted(cmd(1), None)) ++
      dup.map(_(cmd(2))) ++ Vector(ModelCompleted(cmd(2), None))
    val trace = Machine.run(spec, obs)
    assertEquals(
      trace.state.outcome,
      Some(
        Outcome.Failed(RunError.InvalidModelReply("tool call id 'x' appears more than once in one reply", 2))
      )
    )
    assert(!trace.commands.exists(_.isInstanceOf[Command.ExecuteTool]))

  test("a retryable model failure retries the same step, and the retry counts as a model call"):
    val error = ModelError("overloaded", retryable = true)
    val (state, ts) = steps(Started(hello), ModelFailed(cmd(1), error))
    assertEquals(
      ts.last.commands,
      Vector(Command.CallModel(cmd(2), request(hello), 2, None))
    )
    assertEquals(ts.last.events.head, RunEvent.ModelCallFailed(cmd(1), error, retrying = true))
    assertEquals((state.step, state.modelCalls), (1, 2))
    assertEquals(state.ledger, Vector(LedgerEntry(cmd(1), estimated(hello))))

  test("partial output from a failed attempt is discarded before the retry"):
    val trace = Machine.run(
      spec,
      Vector(
        Started(hello),
        ModelChunkReceived(cmd(1), ModelChunk.Text("half an ans")),
        ModelFailed(cmd(1), ModelError("connection reset", retryable = true)),
        ModelChunkReceived(cmd(2), ModelChunk.Text("Full answer.")),
        ModelCompleted(cmd(2), None)
      )
    )
    assertEquals(trace.state.outcome, Some(Outcome.Succeeded("Full answer.")))

  test("retries stop at maxAttemptsPerCall; non-retryable errors fail at once"):
    val transient = ModelError("overloaded", retryable = true)
    assertEquals(
      outcomeOf(Started(hello), ModelFailed(cmd(1), transient), ModelFailed(cmd(2), transient)),
      Some(Outcome.Failed(RunError.ModelFailure(transient, attempts = 2)))
    )
    val fatal = ModelError("invalid api key", retryable = false)
    assertEquals(
      outcomeOf(Started(hello), ModelFailed(cmd(1), fatal)),
      Some(Outcome.Failed(RunError.ModelFailure(fatal, attempts = 1)))
    )

  test(
    "a deadline while tools run stops the run, aborts the tools still executing, and records them as unknown"
  ):
    val (state, ts) = steps(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", search))),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c2", refund))),
      ModelCompleted(cmd(1), None),
      ToolStarted(cmd(2)),
      ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.True)),
      ToolStarted(cmd(3)),
      DeadlineReached
    )
    val stopped = Outcome.Stopped(StopReason.BudgetExhausted(BudgetLimit.WallTime))
    assertEquals(state.outcome, Some(stopped))
    assertEquals(ts.last.commands, Vector(Command.Abort(Vector(cmd(3)))))
    assertEquals(
      state.phase,
      Phase.Finished(stopped, Vector(InFlight.ToolExecution(cmd(3), call("c2", refund), started = true)))
    )
    // The refund was in flight: whether it happened is unknown, and the run says so.
    val unknown =
      UnknownOutcome(cmd(3), call("c2", refund), ToolEffect.SideEffecting, UnknownReason.AbortedInFlight)
    assertEquals(state.unresolvedSideEffects, Vector(unknown))

  test("a tool requested but not yet started is aborted without becoming unknown: its body never ran"):
    val (state, ts) = steps(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", refund))),
      ModelCompleted(cmd(1), None),
      CancelRequested(CancelSource.Caller)
    )
    assertEquals(ts.last.commands, Vector(Command.Abort(Vector(cmd(2)))))
    assertEquals(
      state.phase,
      Phase.Finished(
        Outcome.Cancelled(CancelSource.Caller),
        Vector(InFlight.ToolExecution(cmd(2), call("c1", refund), started = false))
      )
    )
    assertEquals(state.unknownOutcomes, Vector.empty)
    // A start confirmation that loses the race with the cancel is ignored: nothing may run.
    val late = Machine.transition(spec, state, ToolStarted(cmd(2)))
    assertEquals((late.state, late.commands, late.events), (state, Vector.empty, Vector.empty))

  test("ToolStarted marks the tool started once; a second start is a protocol violation"):
    val (state, ts) = steps(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", search))),
      ModelCompleted(cmd(1), None),
      ToolStarted(cmd(2))
    )
    assertEquals(ts.last.events, Vector(RunEvent.ToolExecutionStarted(cmd(2), call("c1", search))))
    val again = Machine.transition(spec, state, ToolStarted(cmd(2)))
    assert(again.state.outcome.exists(_.isInstanceOf[Outcome.Failed]))

  test("cancelling mid-stream aborts the model call and records its usage as an estimate"):
    val (state, ts) = steps(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.Text("Let me")),
      CancelRequested(CancelSource.ConsumerGone)
    )
    assertEquals(state.outcome, Some(Outcome.Cancelled(CancelSource.ConsumerGone)))
    assertEquals(ts.last.commands, Vector(Command.Abort(Vector(cmd(1)))))
    assertEquals(
      state.ledger,
      Vector(LedgerEntry(cmd(1), estimated(hello, PartialReply("Let me", Vector.empty))))
    )

  test("cancelling before the run starts finishes it with nothing to abort"):
    val (state, ts) = steps(CancelRequested(CancelSource.Caller))
    assertEquals(state.outcome, Some(Outcome.Cancelled(CancelSource.Caller)))
    assertEquals(ts.last.commands, Vector.empty)

  test("an unknown outcome of a side-effecting tool stops the run and aborts the rest of the batch"):
    val (state, ts) = steps(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", refund))),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c2", search))),
      ModelCompleted(cmd(1), None),
      ToolStarted(cmd(2)),
      ToolStarted(cmd(3)),
      ToolFinished(cmd(2), ToolOutcome.Unknown(UnknownReason.TimedOut))
    )
    assertEquals(
      state.outcome,
      Some(
        Outcome.Stopped(
          StopReason.UnknownToolOutcome(call("c1", refund), ToolEffect.SideEffecting, UnknownReason.TimedOut)
        )
      )
    )
    assertEquals(ts.last.commands, Vector(Command.Abort(Vector(cmd(3)))))
    assertEquals(
      state.unknownOutcomes,
      Vector(
        UnknownOutcome(cmd(2), call("c1", refund), ToolEffect.SideEffecting, UnknownReason.TimedOut),
        UnknownOutcome(cmd(3), call("c2", search), ToolEffect.ReadOnly, UnknownReason.AbortedInFlight)
      )
    )
    assertEquals(state.unresolvedSideEffects.map(_.command), Vector(cmd(2)))

  test("a read-only tool configured to halt stops the run on an unknown outcome"):
    val strict = specWith(searchSpec.copy(onUnknown = UnknownOutcomePolicy.Halt))
    val trace = Machine.run(
      strict,
      Vector(
        Started(hello),
        ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", search))),
        ModelCompleted(cmd(1), None),
        ToolStarted(cmd(2)),
        ToolFinished(cmd(2), ToolOutcome.Unknown(UnknownReason.Abandoned))
      )
    )
    assertEquals(
      trace.state.outcome,
      Some(
        Outcome.Stopped(
          StopReason.UnknownToolOutcome(call("c1", search), ToolEffect.ReadOnly, UnknownReason.Abandoned)
        )
      )
    )

  test("a late settlement never changes the terminal outcome or resumes the run"):
    val obs = Vector(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", refund))),
      ModelCompleted(cmd(1), None),
      ToolStarted(cmd(2)),
      ToolTimedOut(cmd(2)),
      ToolAbandoned(cmd(2))
    )
    val finished = Machine.run(spec, obs).state
    val t = Machine.transition(spec, finished, ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.True)))
    assertEquals(t.state.phase, finished.phase)
    assertEquals((t.commands, t.events), (Vector.empty, Vector.empty))
    assertEquals(t.state.transcript, finished.transcript)
    assertEquals(t.state.unresolvedSideEffects, Vector.empty)
    assertEquals(finished.unresolvedSideEffects.map(_.command), Vector(cmd(2)))

  test("after an unknown side effect, its real outcome is recorded once, without events or commands"):
    val (state, ts) = steps(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", refund))),
      ModelCompleted(cmd(1), None),
      ToolStarted(cmd(2)),
      ToolTimedOut(cmd(2)),
      ToolAbandoned(cmd(2)),
      ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.fromString("refunded"))),
      ToolFinished(cmd(2), ToolOutcome.Failed("duplicate report"))
    )
    assertEquals(
      state.lateSettlements,
      Vector(LateSettlement(cmd(2), call("c1", refund), ToolOutcome.Succeeded(Json.fromString("refunded"))))
    )
    assert(ts.drop(7).forall(t => t.commands.isEmpty && t.events.isEmpty))

  test("a preparation failure answers the call with an error; it is not an execution outcome"):
    val (state, ts) = steps(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", refund))),
      ModelCompleted(cmd(1), None),
      ToolPreparationFailed(cmd(2), "invalid arguments for tool 'refund': cents must be positive")
    )
    assertEquals(
      ts.last.events.head,
      RunEvent.ToolPreparationFailed(
        cmd(2),
        call("c1", refund),
        "invalid arguments for tool 'refund': cents must be positive"
      )
    )
    assert(!ts.last.events.exists(_.isInstanceOf[RunEvent.ToolFinished]))
    assertEquals(state.unknownOutcomes, Vector.empty)
    assert(
      state.transcript.contains(
        Message.ToolResult(
          CallId("c1"),
          refund,
          ToolResultContent.Error("invalid arguments for tool 'refund': cents must be positive")
        )
      )
    )

  test("impossible execution transitions are protocol violations"):
    def outcomeAfter(obs: Observation*) = steps(
      (Vector(
        Started(hello),
        ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", refund))),
        ModelCompleted(cmd(1), None)
      ) ++ obs)*
    )._1.outcome
    def isViolation(o: Option[Outcome]) = o.exists {
      case Outcome.Failed(_: RunError.ProtocolViolation) => true
      case _ => false
    }
    // Finishing a tool that never started.
    assert(isViolation(outcomeAfter(ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.True)))))
    // Preparation failing after the body started.
    assert(isViolation(outcomeAfter(ToolStarted(cmd(2)), ToolPreparationFailed(cmd(2), "late"))))
    // Starting a tool whose preparation already failed.
    assert(isViolation(outcomeAfter(ToolPreparationFailed(cmd(2), "bad"), ToolStarted(cmd(2)))))

  test("an unknown outcome of a read-only tool is reported to the model, and a later settlement is an event"):
    val (state, ts) = steps(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", search))),
      ModelCompleted(cmd(1), None),
      ToolStarted(cmd(2)),
      ToolTimedOut(cmd(2)),
      ToolAbandoned(cmd(2)),
      ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.True))
    )
    assert(
      state.transcript.contains(
        Message.ToolResult(CallId("c1"), search, ToolResultContent.OutcomeUnknown(UnknownReason.Abandoned))
      )
    )
    assertEquals(
      ts.last.events,
      Vector(RunEvent.ToolTerminated(cmd(2), call("c1", search), ToolOutcome.Succeeded(Json.True)))
    )
    assertEquals(state.outcome, None)
    // The model is not told; the settlement is recorded for inspection only.
    assertEquals(ts.last.commands, Vector.empty)

  // ---- execution lifecycle (increment 8) ----

  private def lifecycleOf(state: RunState, c: Int): Option[ExecutionStatus] =
    state.executions.find(_.command == cmd(c)).map(_.status)

  test("cancellation requested, completed and abandoned are distinct, and the lifecycle only moves forwards"):
    val prefix = Vector(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", search))),
      ModelCompleted(cmd(1), None),
      ToolStarted(cmd(2))
    )
    val running = Machine.run(spec, prefix).state
    assertEquals(lifecycleOf(running, 2), Some(ExecutionStatus.Running))
    val requested = Machine.run(spec, prefix :+ ToolTimedOut(cmd(2)))
    assertEquals(
      lifecycleOf(requested.state, 2),
      Some(ExecutionStatus.CancelRequested(UnknownReason.TimedOut))
    )
    assert(requested.events.last.isInstanceOf[RunEvent.ToolCancellationRequested])
    assertEquals(requested.state.outcome, None) // still waiting: the call is not answered yet
    // Completed: the body stopped within the grace period.
    val completed = Machine.run(
      spec,
      prefix ++ Vector(
        ToolTimedOut(cmd(2)),
        ToolFinished(cmd(2), ToolOutcome.Unknown(UnknownReason.TimedOut))
      )
    )
    assertEquals(
      lifecycleOf(completed.state, 2),
      Some(ExecutionStatus.Terminated(ToolOutcome.Unknown(UnknownReason.TimedOut)))
    )
    // Abandoned: Sig stopped waiting; the body may still run.
    val abandoned = Machine.run(spec, prefix ++ Vector(ToolTimedOut(cmd(2)), ToolAbandoned(cmd(2))))
    assertEquals(lifecycleOf(abandoned.state, 2), Some(ExecutionStatus.Abandoned(UnknownReason.TimedOut)))
    assert(abandoned.events.contains(RunEvent.ToolAbandoned(cmd(2), call("c1", search))))
    // Abandoning without a cancellation, or timing out twice, are impossible transitions.
    def violation(obs: Observation*) = Machine.run(spec, prefix ++ obs).state.outcome.exists {
      case Outcome.Failed(_: RunError.ProtocolViolation) => true
      case _ => false
    }
    assert(violation(ToolAbandoned(cmd(2))))
    assert(violation(ToolTimedOut(cmd(2)), ToolTimedOut(cmd(2))))
    // A body that terminated cannot finish again while the run is active.
    assert(
      violation(
        ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.True)),
        ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.True))
      )
    )

  test("an abandoned execution keeps its slot, across batches, until it terminates"):
    val one = AgentSpec
      .of(tools = Vector(searchSpec), budget = Budget.default.copy(maxConcurrentTools = 1))
      .fold(e => throw e, identity)
    val (state, ts) = stepsWith(
      one,
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", search))),
      ModelCompleted(cmd(1), None),
      ToolStarted(cmd(2)),
      ToolTimedOut(cmd(2)),
      ToolAbandoned(cmd(2)), // answered as unknown; the next model call is issued
      ModelChunkReceived(cmd(3), ModelChunk.ToolCallChunk(call("c2", search))),
      ModelCompleted(cmd(3), None), // the only slot is still held by c1: c2 waits
      ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.True)) // c1 stops: c2 is sent
    )
    assert(ts(7).commands.isEmpty, "no execution while the abandoned body holds the slot")
    assertEquals(ts(8).commands, Vector(Command.ExecuteTool(cmd(4), call("c2", search))))
    assertEquals(
      ts(8).events.head,
      RunEvent.ToolTerminated(cmd(2), call("c1", search), ToolOutcome.Succeeded(Json.True))
    )
    assertEquals(state.lateSettlements.map(_.command), Vector(cmd(2)))

  test("a termination with an unknown outcome settles nothing: the side effect stays unresolved"):
    val (state, _) = steps(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", refund))),
      ModelCompleted(cmd(1), None),
      ToolStarted(cmd(2)),
      CancelRequested(CancelSource.Caller),
      ToolFinished(cmd(2), ToolOutcome.Unknown(UnknownReason.AbortedInFlight)) // cancellation completed
    )
    assertEquals(
      lifecycleOf(state, 2),
      Some(ExecutionStatus.Terminated(ToolOutcome.Unknown(UnknownReason.AbortedInFlight)))
    )
    assertEquals(state.lateSettlements, Vector.empty)
    assertEquals(state.unresolvedSideEffects.map(_.command), Vector(cmd(2)))

  test("after the finish, an aborted execution can be abandoned and later terminate; the outcome is frozen"):
    val (state, ts) = steps(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", refund))),
      ModelCompleted(cmd(1), None),
      ToolStarted(cmd(2)),
      DeadlineReached,
      ToolAbandoned(cmd(2)),
      ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.True))
    )
    val stopped = Outcome.Stopped(StopReason.BudgetExhausted(BudgetLimit.WallTime))
    assertEquals(ts(4).state.outcome, Some(stopped))
    assertEquals(
      lifecycleOf(ts(4).state, 2),
      Some(ExecutionStatus.CancelRequested(UnknownReason.AbortedInFlight))
    )
    assertEquals(lifecycleOf(ts(5).state, 2), Some(ExecutionStatus.Abandoned(UnknownReason.AbortedInFlight)))
    assertEquals(state.outcome, Some(stopped))
    assert(ts.drop(5).forall(t => t.commands.isEmpty && t.events.isEmpty))
    assertEquals(lifecycleOf(state, 2), Some(ExecutionStatus.Terminated(ToolOutcome.Succeeded(Json.True))))
    assertEquals(state.unresolvedSideEffects, Vector.empty)

  test("a tool aborted by cancellation can still settle after the run finished"):
    val (state, _) = steps(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", refund))),
      ModelCompleted(cmd(1), None),
      ToolStarted(cmd(2)),
      CancelRequested(CancelSource.Caller),
      ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.True))
    )
    assertEquals(state.outcome, Some(Outcome.Cancelled(CancelSource.Caller)))
    assertEquals(state.lateSettlements.map(_.command), Vector(cmd(2)))

  test("the terminal state absorbs every further observation"):
    val done = Machine.run(spec, Vector(Started(hello), ModelCompleted(cmd(1), None))).state
    val later = Vector(
      Started(hello),
      ModelChunkReceived(cmd(1), ModelChunk.Text("x")),
      ModelCompleted(cmd(1), None),
      ToolStarted(cmd(9)),
      ToolFinished(cmd(9), ToolOutcome.Succeeded(Json.True)),
      DeadlineReached,
      CancelRequested(CancelSource.Caller)
    )
    later.foreach { obs =>
      assertEquals(Machine.transition(spec, done, obs), Transition(done, Vector.empty, Vector.empty))
    }

  // ---- protocol violations ----

  private def violation(observations: Observation*): Option[String] =
    outcomeOf(observations*) match
      case Some(Outcome.Failed(RunError.ProtocolViolation(detail))) => Some(detail)
      case _ => None

  test("starting twice is a protocol violation"):
    assertEquals(violation(Started(hello), Started(hello)), Some("Started is not valid while AwaitingModel"))

  test("a model observation before the run started is a protocol violation"):
    assertEquals(
      violation(ModelCompleted(cmd(1), None)),
      Some("ModelCompleted is not valid while NotStarted")
    )

  test("a chunk for a command that is not in flight is a protocol violation, and the real call is aborted"):
    val (state, ts) = steps(Started(hello), ModelChunkReceived(cmd(7), ModelChunk.Text("stale")))
    assert(state.outcome.exists(_.isInstanceOf[Outcome.Failed]))
    assertEquals(ts.last.commands, Vector(Command.Abort(Vector(cmd(1)))))

  test("a tool result while waiting for the model, or for an unknown command, is a protocol violation"):
    assert(violation(Started(hello), ToolFinished(cmd(1), ToolOutcome.Succeeded(Json.True))).isDefined)
    assert(
      violation(
        Started(hello),
        ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", search))),
        ModelCompleted(cmd(1), None),
        ToolFinished(cmd(99), ToolOutcome.Succeeded(Json.True))
      ).isDefined
    )

  test("reporting the same tool twice is a protocol violation"):
    assert(
      violation(
        Started(hello),
        ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c1", search))),
        ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(call("c2", search))),
        ModelCompleted(cmd(1), None),
        ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.True)),
        ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.True))
      ).isDefined
    )
