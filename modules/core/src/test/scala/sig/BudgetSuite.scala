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

/**
 * Increment 3: budgets are enforced before commands are issued, and exhaustion is a normal stop (ADR-0006).
 */
class BudgetSuite extends FunSuite:

  private def budgeted(f: Budget => Budget, attempts: Int = 3): AgentSpec = AgentSpec
    .of(tools = spec.tools, budget = f(Budget.default), retry = RetryPolicy(attempts))
    .fold(e => throw e, identity)

  private def stoppedBy(limit: BudgetLimit) = Some(Outcome.Stopped(StopReason.BudgetExhausted(limit)))

  private def toolChunk(c: Long, id: String, tool: ToolName) =
    ModelChunkReceived(cmd(c), ModelChunk.ToolCallChunk(call(id, tool)))

  // ---- model calls ----

  test("a budget of one model call allows exactly one call, and blocks the retry"):
    val s = budgeted(_.copy(maxModelCalls = 1))
    val error = ModelError("overloaded", retryable = true)
    val trace = Machine.run(s, Vector(Started(hello), ModelFailed(cmd(1), error)))
    assertEquals(trace.commands.collect { case c: Command.CallModel => c.id }, Vector(cmd(1)))
    assertEquals(trace.state.outcome, stoppedBy(BudgetLimit.ModelCalls))
    // The failure event reports honestly that no retry was issued.
    assert(trace.events.contains(RunEvent.ModelCallFailed(cmd(1), error, retrying = false)))

  test("retries count against maxModelCalls: the budget, not the retry policy, ends the run"):
    val s = budgeted(_.copy(maxModelCalls = 2), attempts = 5)
    val error = ModelError("overloaded", retryable = true)
    val trace = Machine.run(s, Vector(Started(hello), ModelFailed(cmd(1), error), ModelFailed(cmd(2), error)))
    assertEquals(trace.state.modelCalls, 2)
    assertEquals(trace.state.outcome, stoppedBy(BudgetLimit.ModelCalls))

  test("a rejected (ambiguous) reply uses up a model call"):
    val s = budgeted(_.copy(maxModelCalls = 1))
    val trace = Machine.run(
      s,
      Vector(
        Started(hello),
        toolChunk(1, "x", search),
        toolChunk(1, "x", lookup),
        ModelCompleted(cmd(1), None)
      )
    )
    assertEquals(trace.state.outcome, stoppedBy(BudgetLimit.ModelCalls))
    assert(!trace.commands.exists(_.isInstanceOf[Command.ExecuteTool]))

  test("when the model budget runs out after a tool batch, the results are kept and the run stops"):
    val s = budgeted(_.copy(maxModelCalls = 1))
    val trace = Machine.run(
      s,
      Vector(
        Started(hello),
        toolChunk(1, "c1", search),
        ModelCompleted(cmd(1), None),
        ToolStarted(cmd(2)),
        ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.True))
      )
    )
    assertEquals(trace.state.outcome, stoppedBy(BudgetLimit.ModelCalls))
    assertEquals(
      trace.state.transcript.last,
      Message.ToolResult(CallId("c1"), search, ToolResultContent.Output(Json.True))
    )
    // Nothing was in flight, so nothing is aborted.
    assert(!trace.commands.exists(_.isInstanceOf[Command.Abort]))
    assertEquals(
      trace.state.phase,
      Phase.Finished(Outcome.Stopped(StopReason.BudgetExhausted(BudgetLimit.ModelCalls)), Vector.empty)
    )

  // ---- tool calls ----

  test("a zero tool budget: the first reply that needs a tool stops the run, and no tool runs"):
    val s = budgeted(_.copy(maxToolCalls = 0))
    val trace =
      Machine.run(s, Vector(Started(hello), toolChunk(1, "c1", search), ModelCompleted(cmd(1), None)))
    assertEquals(trace.state.outcome, stoppedBy(BudgetLimit.ToolCalls))
    assertEquals(trace.state.toolCalls, 0)
    assert(!trace.commands.exists(_.isInstanceOf[Command.ExecuteTool]))

  test("a zero tool budget does not stop a run that never needs a tool"):
    val s = budgeted(_.copy(maxToolCalls = 0))
    val text = Machine.run(s, Vector(Started(hello), ModelCompleted(cmd(1), None)))
    assertEquals(text.state.outcome, Some(Outcome.Succeeded("")))
    // Unknown tools are answered with an error without running, so they need no budget.
    val unknown = Machine.run(
      s,
      Vector(Started(hello), toolChunk(1, "c1", ToolName("missing")), ModelCompleted(cmd(1), None))
    )
    assertEquals(unknown.state.outcome, None)
    assertEquals(unknown.commands.collect { case c: Command.CallModel => c.id }, Vector(cmd(1), cmd(2)))

  test("a batch that exactly uses the remaining tool budget runs in full"):
    val s = budgeted(_.copy(maxToolCalls = 2))
    val trace = Machine.run(
      s,
      Vector(
        Started(hello),
        toolChunk(1, "c1", search),
        toolChunk(1, "c2", lookup),
        ModelCompleted(cmd(1), None)
      )
    )
    assertEquals(trace.commands.collect { case Command.ExecuteTool(_, c) => c.id.value }, Vector("c1", "c2"))
    assertEquals(trace.state.outcome, None)

  test("a batch larger than the remaining tool budget runs none of its calls (all or nothing)"):
    val s = budgeted(_.copy(maxToolCalls = 3))
    val trace = Machine.run(
      s,
      Vector(
        Started(hello),
        toolChunk(1, "c1", search),
        toolChunk(1, "c2", lookup),
        ModelCompleted(cmd(1), None),
        ToolStarted(cmd(2)),
        ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.True)),
        ToolStarted(cmd(3)),
        ToolFinished(cmd(3), ToolOutcome.Succeeded(Json.True)),
        toolChunk(4, "c3", search),
        toolChunk(4, "c4", refund),
        ModelCompleted(cmd(4), None)
      )
    )
    assertEquals(trace.commands.collect { case Command.ExecuteTool(_, c) => c.id.value }, Vector("c1", "c2"))
    assertEquals(trace.state.toolCalls, 2)
    assertEquals(trace.state.outcome, stoppedBy(BudgetLimit.ToolCalls))

  // ---- tokens ----

  test("a token budget smaller than the first request stops the run before any model call"):
    val s = budgeted(_.copy(maxTotalTokens = Some(1)))
    val trace = Machine.run(s, Vector(Started(hello)))
    assertEquals(trace.commands, Vector.empty)
    assertEquals(trace.state.outcome, stoppedBy(BudgetLimit.TotalTokens))
    assertEquals(
      trace.events,
      Vector(
        RunEvent.RunStarted(1),
        RunEvent.RunFinished(Outcome.Stopped(StopReason.BudgetExhausted(BudgetLimit.TotalTokens)))
      )
    )

  test("the output cap is the room left in the token budget, never above the per-call limit"):
    val input = TokenEstimate.ofRequest(request(hello, budgeted(identity)))
    def capFor(total: Option[Long], perCall: Option[Int]) =
      Machine
        .run(
          budgeted(_.copy(maxTotalTokens = total, maxOutputTokensPerCall = perCall)),
          Vector(Started(hello))
        )
        .commands
        .collect { case c: Command.CallModel => c.maxOutputTokens }
    assertEquals(capFor(None, None), Vector(None))
    assertEquals(capFor(None, Some(50)), Vector(Some(50)))
    assertEquals(capFor(Some(input + 10), Some(50)), Vector(Some(10)))
    assertEquals(capFor(Some(input + 500), Some(50)), Vector(Some(50)))
    assertEquals(capFor(Some(input + 1), None), Vector(Some(1)))
    assertEquals(capFor(Some(input), None), Vector.empty)

  test("observed usage is counted as reported, and the next call is refused when nothing is left"):
    val input = TokenEstimate.ofRequest(request(hello, budgeted(identity)))
    val s = budgeted(_.copy(maxTotalTokens = Some(input + 100)))
    val trace = Machine.run(
      s,
      Vector(Started(hello), toolChunk(1, "c1", search), ModelCompleted(cmd(1), Some(Usage(input + 60, 40))))
    )
    assertEquals(trace.state.tokensCounted, input + 100)
    // The batch runs: tools spend no tokens. The next model call is what the budget refuses.
    assertEquals(trace.commands.collect { case Command.ExecuteTool(_, c) => c.id.value }, Vector("c1"))
    val running = Machine.transition(s, trace.state, ToolStarted(cmd(2))).state
    val after = Machine.transition(s, running, ToolFinished(cmd(2), ToolOutcome.Succeeded(Json.True)))
    assertEquals(after.state.outcome, stoppedBy(BudgetLimit.TotalTokens))
    assert(!after.commands.exists(_.isInstanceOf[Command.CallModel]))

  test("observed usage above the estimate is recorded as observed, so a run may overshoot a token limit"):
    val input = TokenEstimate.ofRequest(request(hello, budgeted(identity)))
    val s = budgeted(_.copy(maxTotalTokens = Some(input + 10)))
    val trace = Machine.run(s, Vector(Started(hello), ModelCompleted(cmd(1), Some(Usage(input * 3, 10)))))
    assertEquals(trace.state.ledger, Vector(LedgerEntry(cmd(1), UsageReport.Observed(Usage(input * 3, 10)))))
    assert(trace.state.tokensCounted > input + 10)
    assertEquals(trace.state.outcome, Some(Outcome.Succeeded("")))

  test("estimated and observed usage are both counted, and stay distinguishable in the ledger"):
    val error = ModelError("overloaded", retryable = true)
    val trace = Machine.run(
      spec,
      Vector(Started(hello), ModelFailed(cmd(1), error), ModelCompleted(cmd(2), Some(Usage(7, 3))))
    )
    assertEquals(
      trace.state.ledger,
      Vector(LedgerEntry(cmd(1), estimated(hello)), LedgerEntry(cmd(2), UsageReport.Observed(Usage(7, 3))))
    )
    assertEquals(trace.state.tokensCounted, estimated(hello).counted.total + 10)

  // ---- configuration ----

  test("invalid budgets are rejected: zero model calls, zero tokens, per-call cap above the total"):
    def problems(f: Budget => Budget) = AgentSpec.of(budget = f(Budget.default)).left.map(_.problems)
    def outOfRange(setting: Setting, requirement: String) =
      Left(Vector(SpecProblem.OutOfRange(setting, requirement)))
    assertEquals(problems(_.copy(maxModelCalls = 0)), outOfRange(Setting.MaxModelCalls, "must be at least 1"))
    assertEquals(
      problems(_.copy(maxToolCalls = -1)),
      outOfRange(Setting.MaxToolCalls, "must not be negative")
    )
    assertEquals(
      problems(_.copy(maxTotalTokens = Some(0))),
      outOfRange(Setting.MaxTotalTokens, "must be at least 1")
    )
    assertEquals(
      problems(_.copy(maxOutputTokensPerCall = Some(0))),
      outOfRange(Setting.MaxOutputTokensPerCall, "must be at least 1")
    )
    assertEquals(
      problems(_.copy(maxTotalTokens = Some(100), maxOutputTokensPerCall = Some(101))),
      outOfRange(Setting.MaxOutputTokensPerCall, "must not exceed MaxTotalTokens")
    )
    assert(AgentSpec.of(budget = Budget.default.copy(maxToolCalls = 0)).isRight)
