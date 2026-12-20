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
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import org.scalacheck.Prop.{forAll, propBoolean}
import org.scalacheck.Test.Parameters
import sig.Fixtures.*
import sig.Generators.*
import sig.machine.*
import sig.machine.Observation.*
import sig.model.*

/**
 * Invariants of the transition function (ARCHITECTURE.md section 3), checked over two kinds of input:
 *
 *   - `genRun`: an adversarial but mostly well-behaved environment that answers the machine's own commands,
 *     in random orders, with random outcomes, and injects deadlines, cancellations, late settlements and
 *     noise. It reaches deep states (multi-step tool loops, retries, unknown outcomes).
 *   - `genNoise`: arbitrary observation sequences, to show that nothing throws and invariants hold on
 *     garbage.
 */
class MachinePropertiesSuite extends ScalaCheckSuite:

  override def scalaCheckTestParameters: Parameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(1000)

  // ---- generators ----

  private val genSmallUsage: Gen[Usage] = Gen.zip(Gen.choose(0L, 400L), Gen.choose(0L, 200L)).map(Usage(_, _))

  /** Specs with small, varied budgets, so every limit is hit often. */
  private val genBudgetedSpec: Gen[AgentSpec] =
    for
      models <- Gen.choose(1, 6)
      tools <- Gen.choose(0, 5)
      total <- Gen.option(Gen.choose(1L, 3000L))
      perCall <- Gen.option(Gen.choose(1, 500)).map(_.filter(p => total.forall(p <= _)))
      attempts <- Gen.choose(1, 3)
    yield AgentSpec
      .of(
        tools = spec.tools,
        budget = Budget.default.copy(
          maxModelCalls = models,
          maxToolCalls = tools,
          maxTotalTokens = total,
          maxOutputTokensPerCall = perCall
        ),
        retry = RetryPolicy(attempts)
      )
      .fold(sys.error, identity)

  private val genBudgetedRun: Gen[(AgentSpec, Vector[Observation])] =
    genBudgetedSpec.flatMap(s => genRun(60, s).map((s, _)))

  private val callIdPool = Gen.oneOf("a", "b", "c", "d", "e", "f").map(CallId(_))
  private val namePool =
    Gen.frequency(4 -> Gen.oneOf(search, lookup, refund), 1 -> Gen.const(ToolName("missing")))

  private val genReplyChunk: Gen[ModelChunk] = Gen.frequency(
    3 -> genText.map(ModelChunk.Text(_)),
    2 -> Gen.zip(callIdPool, namePool).map((id, n) => ModelChunk.ToolCallChunk(ToolCall(id, n, Json.obj())))
  )

  /**
   * Observations that might plausibly arrive next, weighted towards valid answers to outstanding commands.
   */
  private def nextObservation(state: RunState): Gen[Observation] =
    val signals = Gen.frequency(
      1 -> Gen.const(DeadlineReached),
      1 -> genCancelSource.map(CancelRequested(_))
    )
    val settleable = state.unknownOutcomes.map(_.command) ++ (state.phase match
      case Phase.Finished(_, unresolved) => unresolved.collect { case InFlight.ToolExecution(c, _) => c }
      case _ => Vector.empty)
    val late = Option.when(settleable.nonEmpty)(
      Gen.zip(Gen.oneOf(settleable), genToolOutcome).map(ToolFinished(_, _))
    )
    val valid: Gen[Observation] = state.phase match
      case Phase.NotStarted =>
        Gen.frequency(
          8 -> Gen.nonEmptyListOf(genText.map(Message.User(_))).map(ms => Started(ms.toVector)),
          1 -> Gen.nonEmptyListOf(genMessage).map(ms => Started(ms.toVector)), // usually invalid input
          1 -> Gen.const(Started(Vector.empty))
        )
      case Phase.AwaitingModel(cmd, _, _, _) =>
        Gen.frequency(
          6 -> genReplyChunk.map(ModelChunkReceived(cmd, _)),
          3 -> Gen.option(genSmallUsage).map(ModelCompleted(cmd, _)),
          1 -> genModelError.map(ModelFailed(cmd, _))
        )
      case Phase.AwaitingTools(batch) =>
        val executing = batch.collect { case BatchEntry.Executing(c, _) => c }
        Gen.zip(Gen.oneOf(executing), genToolOutcome).map(ToolFinished(_, _))
      case _: Phase.Finished => genObservation
    Gen.frequency(
      (List(30 -> valid, 2 -> signals, 1 -> genObservation) ++ late.map(4 -> _).toList)*
    )

  private def genRun(maxLength: Int, s: AgentSpec = spec): Gen[Vector[Observation]] =
    def loop(state: RunState, acc: Vector[Observation], remaining: Int): Gen[Vector[Observation]] =
      if remaining == 0 then Gen.const(acc)
      else
        nextObservation(state).flatMap { obs =>
          loop(Machine.transition(s, state, obs).state, acc :+ obs, remaining - 1)
        }
    Gen.choose(1, maxLength).flatMap(loop(RunState.initial, Vector.empty, _))

  private val genNoise: Gen[Vector[Observation]] =
    Gen.frequency(1 -> Gen.const(Vector.empty), 9 -> Gen.listOf(genObservation).map(_.toVector))

  private val genAny: Gen[Vector[Observation]] = Gen.frequency(4 -> genRun(60), 1 -> genNoise)

  // ---- helpers ----

  /** Every (state before, observation, transition) triple of a run. */
  private def stepsOf(
      observations: Vector[Observation],
      s: AgentSpec = spec
  ): Vector[(RunState, Observation, Transition)] =
    observations
      .scanLeft((RunState.initial, Option.empty[(RunState, Observation, Transition)])) {
        case ((state, _), obs) =>
          val t = Machine.transition(s, state, obs)
          (t.state, Some((state, obs, t)))
      }
      .flatMap(_._2)

  private def issuedIds(commands: Vector[Command]): Vector[CommandId] = commands.collect {
    case Command.CallModel(id, _, _, _) => id
    case Command.ExecuteTool(id, _) => id
  }

  // ---- properties ----

  property("transition never throws, on plausible runs or on arbitrary noise"):
    forAll(genAny)(obs => Machine.run(spec, obs).state.step >= 0)

  property("the same observations always produce the same trace"):
    forAll(genAny)(obs => Machine.run(spec, obs) == Machine.run(spec, obs))

  property("once finished, no observation produces a command or an event"):
    forAll(genAny) { obs =>
      stepsOf(obs).forall { case (before, _, t) =>
        !before.isFinished || (t.commands.isEmpty && t.events.isEmpty && t.state.phase == before.phase)
      }
    }

  property("RunFinished is emitted exactly once if the run finished, never otherwise, and is the last event"):
    forAll(genAny) { obs =>
      val trace = Machine.run(spec, obs)
      val finishedEvents = trace.events.collect { case e: RunEvent.RunFinished => e }
      if trace.state.isFinished then
        (finishedEvents == Vector(
          RunEvent.RunFinished(trace.state.outcome.get)
        )) :| "one, matching the outcome" &&
        trace.events.lastOption.contains(finishedEvents.head) :| "last"
      else finishedEvents.isEmpty :| "none while running"
    }

  property("command ids are unique and strictly increasing"):
    forAll(genAny) { obs =>
      val ids = issuedIds(Machine.run(spec, obs).commands).map(_.value)
      ids == ids.sorted.distinct
    }

  property("each tool call id is executed at most once"):
    forAll(genAny) { obs =>
      val executed = Machine.run(spec, obs).commands.collect { case Command.ExecuteTool(_, c) => c.id }
      executed.distinct == executed
    }

  property("only tools declared in the spec are ever executed"):
    forAll(genAny) { obs =>
      Machine.run(spec, obs).commands.forall {
        case Command.ExecuteTool(_, c) => spec.tool(c.name).isDefined
        case _ => true
      }
    }

  property("an unknown outcome of a tool whose policy is to halt stops the run in that same transition"):
    forAll(genRun(60)) { obs =>
      stepsOf(obs).forall { case (before, o, t) =>
        val executingSideEffect = (before.phase, o) match
          case (Phase.AwaitingTools(batch), ToolFinished(cmd, _: ToolOutcome.Unknown)) =>
            batch.exists {
              case BatchEntry.Executing(`cmd`, call) =>
                spec.tool(call.name).exists(_.onUnknown == UnknownOutcomePolicy.Halt)
              case _ => false
            }
          case _ => false
        !executingSideEffect || (t.state.outcome match
          case Some(Outcome.Stopped(_: StopReason.UnknownToolOutcome)) =>
            !t.commands.exists(_.isInstanceOf[Command.ExecuteTool])
          case _ => false)
      }
    }

  property("Abort names only commands that were issued and not yet answered"):
    forAll(genAny) { obs =>
      stepsOf(obs).forall { case (before, _, t) =>
        val inFlight: Set[CommandId] = before.phase match
          case Phase.AwaitingModel(cmd, _, _, _) => Set(cmd)
          case Phase.AwaitingTools(batch) => batch.collect { case BatchEntry.Executing(c, _) => c }.toSet
          case _ => Set.empty
        t.commands.forall {
          case Command.Abort(ids) => ids.nonEmpty && ids.toSet.subsetOf(inFlight)
          case _ => true
        }
      }
    }

  property("counters match the commands issued: every model call, including retries, is counted"):
    forAll(genAny) { obs =>
      val trace = Machine.run(spec, obs)
      val calls = trace.commands.collect { case c: Command.CallModel => c }
      val tools = trace.commands.collect { case c: Command.ExecuteTool => c }
      (trace.state.modelCalls == calls.size) :| "model calls" &&
      (trace.state.toolCalls == tools.size) :| "tool calls" &&
      (trace.state.step == calls.count(_.attempt == 1)) :| "steps exclude retries"
    }

  property("once finished, every model call has exactly one ledger entry"):
    forAll(genAny) { obs =>
      val trace = Machine.run(spec, obs)
      trace.state.isFinished ==> {
        val ids = trace.commands.collect { case Command.CallModel(id, _, _, _) => id }
        trace.state.ledger.map(_.command) == ids
      }
    }

  property("every tool result in the transcript answers a call the assistant made earlier"):
    forAll(genRun(60)) { obs =>
      val transcript = Machine.run(spec, obs).state.transcript
      transcript.zipWithIndex.forall {
        case (Message.ToolResult(id, _, _), i) =>
          transcript.take(i).exists {
            case Message.Assistant(_, calls) => calls.exists(_.id == id)
            case _ => false
          }
        case _ => true
      }
    }

  property("the transcript never contains an ambiguous tool call id"):
    forAll(genAny) { obs =>
      val ids = Machine
        .run(spec, obs)
        .state
        .transcript
        .collect { case Message.Assistant(_, calls) => calls.map(_.id) }
        .flatten
      ids.forall(_.value.nonEmpty) && ids.distinct == ids
    }

  property("every tool execution aborted at the finish is recorded as an unknown outcome"):
    forAll(genAny) { obs =>
      val state = Machine.run(spec, obs).state
      state.phase match
        case Phase.Finished(_, aborted) =>
          aborted
            .collect { case InFlight.ToolExecution(cmd, _) => cmd }
            .forall(cmd =>
              state.unknownOutcomes.exists(u => u.command == cmd && u.reason == UnknownReason.AbortedInFlight)
            )
        case _ => true
    }

  property("after the finish the execution record is frozen; only settlement accounting may grow"):
    forAll(genAny) { obs =>
      stepsOf(obs).forall { case (before, _, t) =>
        !before.isFinished || {
          val (b, a) = (before, t.state)
          a.phase == b.phase && a.transcript == b.transcript && a.ledger == b.ledger && a.modelCalls == b.modelCalls &&
          a.toolCalls == b.toolCalls && a.unknownOutcomes == b.unknownOutcomes &&
          a.lateSettlements.startsWith(
            b.lateSettlements
          ) && a.lateSettlements.size - b.lateSettlements.size <= 1
        }
      }
    }

  property("late settlements are recorded at most once per command"):
    forAll(genAny) { obs =>
      val settled = Machine.run(spec, obs).state.lateSettlements.map(_.command)
      settled.distinct == settled
    }

  // ---- budgets (ADR-0006) ----

  property("no emitted command exceeds an enforceable budget"):
    forAll(genBudgetedRun) { (s, obs) =>
      val b = s.budget
      stepsOf(obs, s).forall { case (_, _, t) =>
        t.state.modelCalls <= b.maxModelCalls &&
        t.state.toolCalls <= b.maxToolCalls &&
        t.commands.forall {
          case Command.CallModel(_, request, _, cap) =>
            val input = TokenEstimate.ofRequest(request)
            (cap.forall(_ >= 1) && b.maxOutputTokensPerCall.forall(per => cap.exists(_ <= per)) &&
            b.maxTotalTokens.forall(total => cap.exists(c => t.state.tokensCounted + input + c <= total)))
          case _ => true
        }
      }
    }

  property("budget exhaustion is a normal Stopped outcome that issues no further work"):
    forAll(genBudgetedRun) { (s, obs) =>
      stepsOf(obs, s).forall { case (_, _, t) =>
        t.state.outcome match
          case Some(Outcome.Stopped(StopReason.BudgetExhausted(limit)))
              if t.events.lastOption.exists(_.isInstanceOf[RunEvent.RunFinished]) =>
            limit match
              case BudgetLimit.WallTime => true
              case _ =>
                !t.commands.exists(c =>
                  c.isInstanceOf[Command.CallModel] || c.isInstanceOf[Command.ExecuteTool]
                )
          case _ => true
      }
    }

  property("a model call is refused only when a limit really leaves no room"):
    forAll(genBudgetedRun) { (s, obs) =>
      val b = s.budget
      stepsOf(obs, s).forall { case (_, _, t) =>
        t.state.outcome match
          case Some(Outcome.Stopped(StopReason.BudgetExhausted(BudgetLimit.ModelCalls)))
              if t.events.lastOption.exists(_.isInstanceOf[RunEvent.RunFinished]) =>
            t.state.modelCalls == b.maxModelCalls
          case Some(Outcome.Stopped(StopReason.BudgetExhausted(BudgetLimit.TotalTokens)))
              if t.events.lastOption.exists(_.isInstanceOf[RunEvent.RunFinished]) =>
            val request = ModelRequest(s.instructions, t.state.transcript, s.tools)
            b.maxTotalTokens.exists(total =>
              t.state.tokensCounted + TokenEstimate.ofRequest(request) >= total
            )
          case Some(Outcome.Stopped(StopReason.BudgetExhausted(BudgetLimit.ToolCalls)))
              if t.events.lastOption.exists(_.isInstanceOf[RunEvent.RunFinished]) =>
            t.state.transcript.lastOption.exists {
              case Message.Assistant(_, calls) =>
                calls.count(c => s.tool(c.name).isDefined) > b.maxToolCalls - t.state.toolCalls
              case _ => false
            }
          case _ => true
      }
    }

  test("the budgeted generator hits every enforceable limit"):
    val outcomes =
      Gen.listOfN(500, genBudgetedRun).sample.get.flatMap((s, obs) => Machine.run(s, obs).state.outcome)
    BudgetLimit.values.foreach { limit =>
      assert(outcomes.contains(Outcome.Stopped(StopReason.BudgetExhausted(limit))), s"never hit $limit")
    }

  test("the run generator reaches the interesting states (guards against a vacuous generator)"):
    val samples = Gen.listOfN(500, genRun(60)).sample.get.map(obs => Machine.run(spec, obs).state)
    val outcomes = samples.flatMap(_.outcome)
    assert(outcomes.exists(_.isInstanceOf[Outcome.Succeeded]), "no success")
    assert(
      outcomes.exists { case Outcome.Stopped(_: StopReason.UnknownToolOutcome) => true; case _ => false },
      "no unknown side effect"
    )
    assert(
      outcomes.exists { case Outcome.Failed(_: RunError.ModelFailure) => true; case _ => false },
      "no model failure"
    )
    assert(outcomes.exists(_.isInstanceOf[Outcome.Cancelled]), "no cancellation")
    assert(samples.exists(_.step >= 3), "no run reached step 3")
    assert(samples.exists(s => s.modelCalls > s.step), "no retries")
    assert(samples.exists(_.lateSettlements.nonEmpty), "no late settlements")
