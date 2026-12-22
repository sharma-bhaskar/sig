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
import munit.FunSuite
import sig.Fixtures.*
import sig.machine.*
import sig.machine.Observation.*
import sig.model.*

/** Increment 4: tool policies and approval (ADR-0013). */
class ApprovalSuite extends FunSuite:

  private val guarded = specWith(searchSpec, lookupSpec, guardedRefundSpec)
  private val halting = AgentSpec
    .of(tools = guarded.tools, retry = RetryPolicy(2), onDenial = DenialPolicy.Halt)
    .fold(e => throw e, identity)
  private def withDenied(onDenial: DenialPolicy) = AgentSpec
    .of(
      tools = Vector(searchSpec, lookupSpec.copy(policy = ToolPolicy.Deny), guardedRefundSpec),
      onDenial = onDenial
    )
    .fold(e => throw e, identity)

  private val refundCall = ToolCall(CallId("r1"), refund, Json.obj("orderId" -> Json.fromString("A-17")))

  private def ask(calls: ToolCall*): Vector[Observation] =
    Started(hello) +: calls.toVector.map(c => ModelChunkReceived(cmd(1), ModelChunk.ToolCallChunk(c))) :+
      ModelCompleted(cmd(1), None)

  private def executed(trace: Trace): Vector[ToolCall] = trace.commands.collect {
    case Command.ExecuteTool(_, c) => c
  }

  // ---- the three policies ----

  test("defaults: read-only tools run automatically, side-effecting tools require approval"):
    assertEquals(searchSpec.policy, ToolPolicy.Auto)
    assertEquals(ToolSpec.sideEffecting(refund, "d", Json.obj()).policy, ToolPolicy.RequireApproval)

  test("an auto tool executes at once, without asking anyone"):
    val trace = Machine.run(guarded, ask(call("c1", search)))
    assertEquals(trace.commands.last, Command.ExecuteTool(cmd(2), call("c1", search)))
    assert(!trace.commands.exists(_.isInstanceOf[Command.RequestApproval]))

  test("an approval-required tool is not executed until its exact call is approved"):
    val asked = Machine.run(guarded, ask(refundCall))
    assertEquals(asked.commands.last, Command.RequestApproval(cmd(2), refundCall))
    assertEquals(executed(asked), Vector.empty)
    assertEquals(asked.state.toolCalls, 0)

    val t =
      Machine.transition(guarded, asked.state, ApprovalDecided(cmd(2), refundCall, ApprovalDecision.Approved))
    assertEquals(t.commands, Vector(Command.ExecuteTool(cmd(3), refundCall)))
    assertEquals(
      t.events,
      Vector(
        RunEvent.ApprovalGranted(cmd(2), refundCall),
        RunEvent.ToolExecutionRequested(cmd(3), refundCall)
      )
    )
    assertEquals(t.state.toolCalls, 1)
    assertEquals(
      t.state.approvals,
      Vector(ApprovalRecord(cmd(2), refundCall, ApprovalResult.Decided(ApprovalDecision.Approved)))
    )

    val running = Machine.transition(guarded, t.state, ToolStarted(cmd(3))).state
    val done = Machine.transition(guarded, running, ToolFinished(cmd(3), ToolOutcome.Succeeded(Json.True)))
    assertEquals(
      done.state.transcript.last,
      Message.ToolResult(CallId("r1"), refund, ToolResultContent.Output(Json.True))
    )

  test("an approver's denial is reported to the model as a structured result, and nothing runs"):
    val trace = Machine.run(
      guarded,
      ask(refundCall) :+ ApprovalDecided(cmd(2), refundCall, ApprovalDecision.Denied("over the refund limit"))
    )
    assertEquals(executed(trace), Vector.empty)
    assert(trace.events.contains(RunEvent.ToolDenied(refundCall, "over the refund limit")))
    assertEquals(
      trace.state.transcript.last,
      Message.ToolResult(CallId("r1"), refund, ToolResultContent.Denied("over the refund limit"))
    )
    // The model is asked again with the denial in front of it.
    assert(trace.commands.last.isInstanceOf[Command.CallModel])
    assertEquals(trace.state.outcome, None)

  test("with the halt policy, an approver's denial stops the run and aborts the rest of the batch"):
    val trace = Machine.run(
      halting,
      ask(call("c1", search), refundCall, call("c3", refund)) ++ Vector(
        ToolStarted(cmd(2)),
        ApprovalDecided(cmd(3), refundCall, ApprovalDecision.Denied("no"))
      )
    )
    assertEquals(trace.state.outcome, Some(Outcome.Stopped(StopReason.ToolDenied(refundCall, "no"))))
    // The search was executing (its outcome is now unknown); the other refund was only awaiting approval.
    assertEquals(trace.commands.last, Command.Abort(Vector(cmd(2), cmd(4))))
    assertEquals(trace.state.unknownOutcomes.map(_.command), Vector(cmd(2)))
    assertEquals(executed(trace), Vector(call("c1", search)))

  test("an unavailable approval refuses the call and is recorded as unavailable, not as a denial"):
    val trace = Machine.run(
      guarded,
      ask(refundCall) :+ ApprovalUnavailable(cmd(2), refundCall, "approval service timed out")
    )
    assertEquals(executed(trace), Vector.empty)
    assert(
      trace.events.contains(RunEvent.ApprovalUnavailable(cmd(2), refundCall, "approval service timed out"))
    )
    assert(!trace.events.exists(_.isInstanceOf[RunEvent.ToolDenied]))
    assertEquals(
      trace.state.approvals,
      Vector(ApprovalRecord(cmd(2), refundCall, ApprovalResult.Unavailable("approval service timed out")))
    )
    assertEquals(
      trace.state.transcript.last,
      Message.ToolResult(
        CallId("r1"),
        refund,
        ToolResultContent.ApprovalUnavailable("approval service timed out")
      )
    )
    // With the halt policy it stops the run, with its own stop reason.
    val halted = Machine.run(halting, ask(refundCall) :+ ApprovalUnavailable(cmd(2), refundCall, "down"))
    assertEquals(
      halted.state.outcome,
      Some(Outcome.Stopped(StopReason.ApprovalUnavailable(refundCall, "down")))
    )
    // A decision after an unavailable result is ignored: the first resolution is final.
    val late =
      Machine.transition(guarded, trace.state, ApprovalDecided(cmd(2), refundCall, ApprovalDecision.Approved))
    assertEquals((late.state, late.commands), (trace.state, Vector.empty))

  test("a call whose policy is Deny is denied without asking anyone, and reported to the model"):
    val trace = Machine.run(withDenied(DenialPolicy.ReportToModel), ask(call("c1", lookup)))
    assertEquals(trace.commands.collect { case c: Command.CallModel => c.id }, Vector(cmd(1), cmd(2)))
    assert(
      !trace.commands.exists(c =>
        c.isInstanceOf[Command.ExecuteTool] || c.isInstanceOf[Command.RequestApproval]
      )
    )
    assert(trace.state.transcript.exists {
      case Message.ToolResult(id, `lookup`, _: ToolResultContent.Denied) => id == CallId("c1")
      case _ => false
    })

  test("with the halt policy, a denied call stops the run before anything in its batch starts"):
    val trace =
      Machine.run(withDenied(DenialPolicy.Halt), ask(call("c1", search), call("c2", lookup), refundCall))
    assertEquals(
      trace.state.outcome,
      Some(
        Outcome.Stopped(
          StopReason.ToolDenied(call("c2", lookup), "tool 'lookup' is not allowed to run (policy: deny)")
        )
      )
    )
    assert(
      !trace.commands.exists(c =>
        c.isInstanceOf[Command.ExecuteTool] || c.isInstanceOf[Command.RequestApproval]
      )
    )
    assert(!trace.commands.exists(_.isInstanceOf[Command.Abort]))

  // ---- mixed batches ----

  test("a mixed batch: auto runs, approval waits, deny and unknown are answered; results keep call order"):
    val s = withDenied(DenialPolicy.ReportToModel)
    val calls = Vector(call("c1", search), refundCall, call("c3", lookup), call("c4", ToolName("missing")))
    val asked = Machine.run(s, ask(calls*))
    assertEquals(
      asked.commands.drop(1),
      Vector(Command.ExecuteTool(cmd(2), call("c1", search)), Command.RequestApproval(cmd(3), refundCall))
    )
    val rest = Vector(
      ApprovalDecided(cmd(3), refundCall, ApprovalDecision.Approved),
      ToolStarted(cmd(4)),
      ToolFinished(cmd(4), ToolOutcome.Succeeded(Json.fromString("refunded"))),
      ToolStarted(cmd(2)),
      ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.fromString("found")))
    )
    val trace = Machine.run(s, ask(calls*) ++ rest)
    val results = trace.state.transcript.collect { case Message.ToolResult(id, _, content) =>
      id.value -> content
    }
    assertEquals(results.map(_._1), Vector("c1", "r1", "c3", "c4"))
    assert(results(2)._2.isInstanceOf[ToolResultContent.Denied])
    assert(results(3)._2.isInstanceOf[ToolResultContent.Error])
    assert(trace.commands.last.isInstanceOf[Command.CallModel])

  test("the batch waits for every approval, even after all auto tools have finished"):
    val trace = Machine.run(
      guarded,
      ask(call("c1", search), refundCall) ++ Vector(
        ToolStarted(cmd(2)),
        ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.True))
      )
    )
    assert(trace.state.phase.isInstanceOf[Phase.AwaitingTools])
    assertEquals(trace.commands.count(_.isInstanceOf[Command.CallModel]), 1)

  // ---- correlation, duplicates, stale and unexpected decisions ----

  test("a decision about different arguments authorizes nothing; the request keeps waiting"):
    val asked = Machine.run(guarded, ask(refundCall)).state
    val tampered = refundCall.copy(arguments = Json.obj("orderId" -> Json.fromString("B-99")))
    val t = Machine.transition(guarded, asked, ApprovalDecided(cmd(2), tampered, ApprovalDecision.Approved))
    assertEquals(t.commands, Vector.empty)
    assertEquals(t.state, asked)
    assertEquals(
      t.events,
      Vector(RunEvent.ApprovalIgnored(cmd(2), "the decision names a different call than the one requested"))
    )
    // The exact call can still be approved, and it is the original arguments that run.
    val ok =
      Machine.transition(guarded, t.state, ApprovalDecided(cmd(2), refundCall, ApprovalDecision.Approved))
    assertEquals(ok.commands, Vector(Command.ExecuteTool(cmd(3), refundCall)))

  test("decisions cannot be swapped between two pending requests"):
    val other = ToolCall(CallId("r2"), refund, Json.obj("orderId" -> Json.fromString("B-99")))
    val asked = Machine.run(guarded, ask(refundCall, other)).state
    val t = Machine.transition(guarded, asked, ApprovalDecided(cmd(2), other, ApprovalDecision.Approved))
    assertEquals(t.commands, Vector.empty)
    assertEquals(t.state, asked)

  test("a decision for an id that is not a pending request is ignored"):
    val asked = Machine.run(guarded, ask(refundCall)).state
    val t = Machine.transition(guarded, asked, ApprovalDecided(cmd(1), refundCall, ApprovalDecision.Approved))
    assertEquals(t.state, asked)
    assertEquals(
      t.events,
      Vector(RunEvent.ApprovalIgnored(cmd(1), "no approval request with this id is awaiting a decision"))
    )

  test("a duplicate or conflicting decision is ignored: the first applied decision is final"):
    val granted =
      Machine.run(guarded, ask(refundCall) :+ ApprovalDecided(cmd(2), refundCall, ApprovalDecision.Approved))
    for decision <- Vector(ApprovalDecision.Approved, ApprovalDecision.Denied("changed my mind")) do
      val t = Machine.transition(guarded, granted.state, ApprovalDecided(cmd(2), refundCall, decision))
      assertEquals(t.state, granted.state)
      assertEquals(t.commands, Vector.empty)
      assertEquals(t.events, Vector(RunEvent.ApprovalIgnored(cmd(2), "the request was already decided")))

  test("a decision arriving while the machine waits for the model is ignored, not a protocol violation"):
    val waiting = Machine.run(guarded, Vector(Started(hello))).state
    val t =
      Machine.transition(guarded, waiting, ApprovalDecided(cmd(1), refundCall, ApprovalDecision.Approved))
    assertEquals(t.state, waiting)
    assertEquals(t.commands, Vector.empty)

  test("a stale decision after the run finished does nothing at all"):
    val cancelled = Machine.run(guarded, ask(refundCall) :+ CancelRequested(CancelSource.Caller)).state
    val t =
      Machine.transition(guarded, cancelled, ApprovalDecided(cmd(2), refundCall, ApprovalDecision.Approved))
    assertEquals((t.state, t.commands, t.events), (cancelled, Vector.empty, Vector.empty))

  // ---- cancellation and deadlines while awaiting approval ----

  test("cancelling while awaiting approval aborts the request; nothing ran, so nothing is unknown"):
    val trace = Machine.run(guarded, ask(refundCall) :+ CancelRequested(CancelSource.Caller))
    assertEquals(trace.state.outcome, Some(Outcome.Cancelled(CancelSource.Caller)))
    assertEquals(trace.commands.last, Command.Abort(Vector(cmd(2))))
    assertEquals(
      trace.state.phase,
      Phase.Finished(Outcome.Cancelled(CancelSource.Caller), Vector(InFlight.Approval(cmd(2), refundCall)))
    )
    assertEquals(trace.state.unknownOutcomes, Vector.empty)
    assertEquals(executed(trace), Vector.empty)

  test("a deadline while awaiting approval stops the run, and a later approval runs nothing"):
    val trace = Machine.run(
      guarded,
      ask(refundCall) ++ Vector(
        DeadlineReached,
        ApprovalDecided(cmd(2), refundCall, ApprovalDecision.Approved)
      )
    )
    assertEquals(trace.state.outcome, Some(Outcome.Stopped(StopReason.BudgetExhausted(BudgetLimit.WallTime))))
    assertEquals(executed(trace), Vector.empty)

  // ---- budgets ----

  test("approval-required calls count towards the batch's tool budget, but only executions use it"):
    val tight = AgentSpec
      .of(tools = guarded.tools, budget = Budget.default.copy(maxToolCalls = 1))
      .fold(e => throw e, identity)
    val tooMany = Machine.run(tight, ask(call("c1", search), refundCall))
    assertEquals(
      tooMany.state.outcome,
      Some(Outcome.Stopped(StopReason.BudgetExhausted(BudgetLimit.ToolCalls)))
    )
    assert(!tooMany.commands.exists(_.isInstanceOf[Command.RequestApproval]))

    val denied = Machine.run(
      tight,
      ask(refundCall) :+ ApprovalDecided(cmd(2), refundCall, ApprovalDecision.Denied("no"))
    )
    assertEquals(denied.state.toolCalls, 0)
