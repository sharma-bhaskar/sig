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
import io.circe.parser.decode
import io.circe.syntax.*
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import org.scalacheck.Prop.{forAll, propBoolean}
import org.scalacheck.Test.Parameters
import org.scalacheck.rng.Seed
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
      concurrency <- Gen.choose(1, 3)
    yield AgentSpec
      .of(
        tools = spec.tools,
        budget = Budget.default.copy(
          maxModelCalls = models,
          maxToolCalls = tools,
          maxConcurrentTools = concurrency,
          maxTotalTokens = total,
          maxOutputTokensPerCall = perCall
        ),
        retry = RetryPolicy(attempts)
      )
      .fold(e => throw e, identity)

  private val genBudgetedRun: Gen[(AgentSpec, Vector[Observation])] =
    genBudgetedSpec.flatMap(s => genRun(60, s).map((s, _)))

  /** Specs whose tools have random policies, with a random denial policy. */
  private val genPolicySpec: Gen[AgentSpec] =
    for
      policies <- Gen.listOfN(
        3,
        Gen.frequency(2 -> ToolPolicy.Auto, 3 -> ToolPolicy.RequireApproval, 1 -> ToolPolicy.Deny)
      )
      onDenial <- Gen.oneOf(DenialPolicy.values.toSeq)
      concurrency <- Gen.choose(1, 3)
    yield AgentSpec
      .of(
        tools =
          Vector(searchSpec, lookupSpec, guardedRefundSpec).zip(policies).map((t, p) => t.copy(policy = p)),
        budget = Budget.default.copy(maxConcurrentTools = concurrency),
        retry = RetryPolicy(2),
        onDenial = onDenial
      )
      .fold(e => throw e, identity)

  private val genPolicyCase: Gen[(AgentSpec, Vector[Observation])] =
    genPolicySpec.flatMap(s => Gen.frequency(4 -> genRun(60, s), 1 -> genNoise).map((s, _)))

  private def policyOf(s: AgentSpec, call: ToolCall): Option[ToolPolicy] = s.tool(call.name).map(_.policy)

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
  private def nextObservation(state: RunState, wide: Boolean): Gen[Observation] =
    val signals = Gen.frequency(
      1 -> Gen.const(DeadlineReached),
      1 -> genCancelSource.map(CancelRequested(_))
    )
    // Executions that may still report: abandoned ones (any phase), and, after the finish, those aborted.
    val lingering = state.executions.collect {
      case e if e.isAbandoned || (state.isFinished && !e.isTerminated) => e
    }
    val lifecycle = lingering.map { e =>
      e.status match
        case _: ExecutionStatus.CancelRequested =>
          Gen.frequency(
            1 -> Gen.const(ToolAbandoned(e.command)),
            2 -> genToolOutcome.map(ToolFinished(e.command, _))
          )
        case _ => genToolOutcome.map(ToolFinished(e.command, _))
    }
    // Stray reports for commands whose outcome is unknown, whatever their lifecycle.
    val stray = Option.when(state.unknownOutcomes.nonEmpty)(
      Gen.zip(Gen.oneOf(state.unknownOutcomes.map(_.command)), genToolOutcome).map(ToolFinished(_, _))
    )
    val late = Option.when(lifecycle.nonEmpty)(Gen.oneOf(lifecycle).flatMap(identity)).toList ++ stray.toList
    val valid: Gen[Observation] = state.phase match
      case Phase.NotStarted =>
        Gen.frequency(
          8 -> Gen.nonEmptyListOf(genText.map(Message.User(_))).map(ms => Started(ms.toVector)),
          1 -> Gen.nonEmptyListOf(genMessage).map(ms => Started(ms.toVector)), // usually invalid input
          1 -> Gen.const(Started(Vector.empty))
        )
      // Wide: replies with many tool calls, so batches exceed the concurrency limit.
      case Phase.AwaitingModel(cmd, _, _, partial) if wide =>
        val fresh = CallId(s"w${cmd.value}-${partial.toolCalls.size}") // unique in the run
        Gen.frequency(
          10 -> namePool.map(n =>
            ModelChunkReceived(cmd, ModelChunk.ToolCallChunk(ToolCall(fresh, n, Json.obj())))
          ),
          2 -> Gen.option(genSmallUsage).map(ModelCompleted(cmd, _))
        )
      case Phase.AwaitingModel(cmd, _, _, _) =>
        Gen.frequency(
          6 -> genReplyChunk.map(ModelChunkReceived(cmd, _)),
          3 -> Gen.option(genSmallUsage).map(ModelCompleted(cmd, _)),
          1 -> genModelError.map(ModelFailed(cmd, _))
        )
      case Phase.AwaitingTools(batch) =>
        val awaiting = batch.collect { case BatchEntry.AwaitingApproval(c, call) => (c, call) }
        val unstarted = batch.collect { case BatchEntry.Executing(c, _, false) => c }
        val running = batch.collect { case BatchEntry.Executing(c, _, true) => c }
        val cancelling = running.filter(c =>
          state.executions.exists(e =>
            e.command == c && e.status.isInstanceOf[ExecutionStatus.CancelRequested]
          )
        )
        val finishes = Option.when(running.nonEmpty)(
          8 -> Gen.frequency(
            6 -> Gen.zip(Gen.oneOf(running), genToolOutcome).map(ToolFinished(_, _)),
            2 -> Gen.oneOf(running).map(ToolTimedOut(_)) // invalid unless still running
          )
        )
        val abandons = Option.when(cancelling.nonEmpty)(4 -> Gen.oneOf(cancelling).map(ToolAbandoned(_)))
        // Mostly starts, sometimes preparation failures, rarely an impossible finish of an unstarted tool.
        val starts = Option.when(unstarted.nonEmpty)(
          8 -> Gen.frequency(
            8 -> Gen.oneOf(unstarted).map(ToolStarted(_)),
            2 -> Gen.zip(Gen.oneOf(unstarted), genText).map(ToolPreparationFailed(_, _)),
            1 -> Gen.zip(Gen.oneOf(unstarted), genToolOutcome).map(ToolFinished(_, _))
          )
        )
        val decisions = Option.when(awaiting.nonEmpty)(8 -> Gen.oneOf(awaiting).flatMap(genDecision))
        Gen.frequency(
          (finishes.toList ++ abandons.toList ++ starts.toList ++ decisions.toList :+
            (1 -> genStrayDecision(state)))*
        )
      case _: Phase.Finished => genObservation
    Gen.frequency(
      (List(30 -> valid, 2 -> signals, 1 -> genObservation, 1 -> genStrayDecision(state)) ++ late
        .map(6 -> _))*
    )

  private val genApprovalDecision: Gen[ApprovalDecision] =
    Gen.frequency(3 -> Gen.const(ApprovalDecision.Approved), 2 -> genText.map(ApprovalDecision.Denied(_)))

  /** A decision for a pending request: usually for the exact call, sometimes for a tampered one. */
  private def genDecision(request: (CommandId, ToolCall)): Gen[Observation] =
    val (cmd, call) = request
    val tampered = Gen
      .oneOf(
        call.copy(arguments = Json.obj("tampered" -> Json.True)),
        call.copy(id = CallId(call.id.value + "'")),
        call.copy(name = ToolName("search"))
      )
      .suchThat(_ != call)
    Gen
      .frequency(6 -> Gen.const(call), 1 -> tampered)
      .flatMap(c => genResolution(cmd, c))

  /** An explicit decision, or (less often) an approval infrastructure failure. */
  private def genResolution(cmd: CommandId, call: ToolCall): Gen[Observation] =
    Gen.frequency(
      5 -> genApprovalDecision.map(ApprovalDecided(cmd, call, _)),
      1 -> genText.map(ApprovalUnavailable(cmd, call, _))
    )

  /** Duplicate, stale or unexpected decisions: for already decided requests, or for arbitrary command ids. */
  private def genStrayDecision(state: RunState): Gen[Observation] =
    val decided = state.approvals.map(r => (r.command, r.call))
    val stale = Option.when(decided.nonEmpty)(
      4 -> Gen.oneOf(decided).flatMap((c, call) => genResolution(c, call))
    )
    val unexpected =
      1 -> Gen.zip(genCommandId, genToolCall).flatMap((c, call) => genResolution(c, call))
    Gen.frequency((stale.toList :+ unexpected)*)

  private def genRun(maxLength: Int, s: AgentSpec = spec, wide: Boolean = false): Gen[Vector[Observation]] =
    def loop(state: RunState, acc: Vector[Observation], remaining: Int): Gen[Vector[Observation]] =
      if remaining == 0 then Gen.const(acc)
      else
        nextObservation(state, wide).flatMap { obs =>
          loop(Machine.transition(s, state, obs).state, acc :+ obs, remaining - 1)
        }
    Gen.choose(1, maxLength).flatMap(loop(RunState.initial, Vector.empty, _))

  private val genNoise: Gen[Vector[Observation]] =
    Gen.frequency(1 -> Gen.const(Vector.empty), 9 -> Gen.listOf(genObservation).map(_.toVector))

  private val genAny: Gen[Vector[Observation]] = Gen.frequency(4 -> genRun(60), 1 -> genNoise)

  // ---- helpers ----

  /** A fixed sample for coverage tests: they check the generators, so they must not depend on luck. */
  private def sampleOf[A](n: Int, gen: Gen[A]): List[A] =
    Gen.listOfN(n, gen).pureApply(Gen.Parameters.default, Seed(20261222L))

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
              case BatchEntry.Executing(`cmd`, call, true) =>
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
          case Phase.AwaitingTools(batch) => batch.collect { case BatchEntry.Executing(c, _, _) => c }.toSet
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

  property("an aborted tool is unknown if and only if it had started"):
    forAll(genAny) { obs =>
      val state = Machine.run(spec, obs).state
      def unknownAborted(cmd: CommandId) =
        state.unknownOutcomes.exists(u => u.command == cmd && u.reason == UnknownReason.AbortedInFlight)
      state.phase match
        case Phase.Finished(_, aborted) =>
          aborted.forall {
            case InFlight.ToolExecution(cmd, _, started) => unknownAborted(cmd) == started
            case _ => true
          }
        case _ => true
    }

  property("only a started tool can finish: finishing an unstarted tool is a protocol violation"):
    forAll(genAny) { obs =>
      stepsOf(obs).forall { case (before, o, t) =>
        (before.phase, o) match
          case (Phase.AwaitingTools(batch), ToolFinished(cmd, _)) if batch.exists {
                case BatchEntry.Executing(`cmd`, _, false) => true
                case _ => false
              } =>
            t.state.outcome.exists {
              case Outcome.Failed(_: RunError.ProtocolViolation) => true
              case _ => false
            }
          case _ => true
      }
    }

  property("a preparation failure is never an execution outcome: no ToolFinished event, nothing unknown"):
    forAll(genAny) { obs =>
      stepsOf(obs).forall { case (before, o, t) =>
        o match
          case ToolPreparationFailed(cmd, _)
              if !before.isFinished && t.events.exists(_.isInstanceOf[RunEvent.ToolPreparationFailed]) =>
            !t.events.exists(_.isInstanceOf[RunEvent.ToolFinished]) &&
            !t.state.unknownOutcomes.exists(_.command == cmd)
          case _ => true
      }
    }

  // ---- bounded parallel execution (increment 7) ----

  private val genConcurrencyCase: Gen[(AgentSpec, Vector[Observation])] =
    Gen.frequency(
      1 -> genBudgetedRun,
      1 -> genPolicyCase,
      3 -> Gen.oneOf(genBudgetedSpec, genPolicySpec).flatMap(s => genRun(60, s, wide = true).map((s, _)))
    )

  property("never more tools are executing than maxConcurrentTools allows"):
    forAll(genConcurrencyCase) { (s, obs) =>
      stepsOf(obs, s).forall { case (_, _, t) =>
        t.state.phase match
          case Phase.AwaitingTools(batch) =>
            batch.count(_.isInstanceOf[BatchEntry.Executing]) + t.state.abandonedRunning.size <=
              s.budget.maxConcurrentTools
          case _ => true
      }
    }

  // ---- replay (increment 9) ----

  property("replaying a run's journal reproduces its trace exactly"):
    forAll(Gen.oneOf(genAny.map((spec, _)), genConcurrencyCase)) { (s, obs) =>
      Replay.run(s, Journal.of(s, obs)) == Right(Machine.run(s, obs))
    }

  property("a journal survives a JSON round trip and replays identically"):
    forAll(genConcurrencyCase) { (s, obs) =>
      val journal = Journal.of(s, obs)
      val back = decode[Journal](journal.asJson.noSpaces)
      back == Right(journal) && back.toOption.flatMap(Replay.run(s, _).toOption).contains(Machine.run(s, obs))
    }

  /** Specs that differ from `spec` in ways that change, sooner or later, what the machine issues. */
  private val changedSpecs: Vector[AgentSpec] = Vector(
    specWith(searchSpec, lookupSpec), // the refund tool removed
    specWith(searchSpec, lookupSpec, guardedRefundSpec), // refunds now need approval
    // Same tools and instructions, so the first model call is identical: these diverge later, if at all.
    sameRequest(retry = RetryPolicy(1)),
    sameRequest(budget = Budget.default.copy(maxConcurrentTools = 1)),
    sameRequest(budget = Budget.default.copy(maxModelCalls = 2))
  )

  private def sameRequest(budget: Budget = Budget.default, retry: RetryPolicy = RetryPolicy(2)): AgentSpec =
    AgentSpec
      .of(Some("You are a support agent."), Vector(searchSpec, lookupSpec, refundSpec), budget, retry)
      .fold(e => throw e, identity)

  test("coverage: changed agents diverge at the first entry, later, or not at all"):
    val divergences = sampleOf(400, Gen.zip(genRun(60), Gen.oneOf(changedSpecs))).map { (obs, changed) =>
      Replay.run(changed, Journal.of(spec, obs)) match
        case Left(ReplayError.Divergence(sequence, _, _, _)) => Some(sequence)
        case _ => None
    }
    assert(divergences.contains(Some(1L)), "no divergence at the first entry")
    assert(divergences.exists(_.exists(_ > 1L)), "no divergence after the first entry")
    assert(divergences.contains(None), "no replay that succeeds with a changed agent")

  property("with a changed agent, replay fails at exactly the first entry whose commands differ"):
    forAll(genRun(60), Gen.oneOf(changedSpecs)) { (obs, changed) =>
      val before = stepsOf(obs, spec).map(_._3.commands)
      val after = stepsOf(obs, changed)
      val firstDifference = before.zip(after).indexWhere((was, now) => was != now._3.commands)
      Replay.run(changed, Journal.of(spec, obs)) match
        case Left(ReplayError.Divergence(sequence, observation, expected, actual)) =>
          (sequence == firstDifference.toLong + 1) :| s"diverged at $sequence, first difference at ${firstDifference + 1}" &&
          observation == obs(firstDifference) && expected == before(firstDifference).map(CommandDigest.of) &&
          actual == after(firstDifference)._3.commands
        case Right(trace) =>
          (firstDifference == -1) :| "replay succeeded despite a difference" && trace == Machine.run(
            changed,
            obs
          )
        case Left(other) => false :| s"unexpected $other"
    }

  // ---- execution lifecycle (increment 8) ----

  private def rank(status: ExecutionStatus): Int = status match
    case ExecutionStatus.Running => 0
    case _: ExecutionStatus.CancelRequested => 1
    case _: ExecutionStatus.Abandoned => 2
    case _: ExecutionStatus.Terminated => 3

  property("an execution's lifecycle only moves forwards, and a terminated one never changes"):
    forAll(genConcurrencyCase) { (s, obs) =>
      stepsOf(obs, s).forall { case (before, _, t) =>
        before.executions.forall { b =>
          t.state.executions.find(_.command == b.command).exists { a =>
            rank(a.status) >= rank(b.status) && (!b.isTerminated || a == b)
          }
        }
      }
    }

  property("only a started tool has an execution, and every started tool has one"):
    forAll(genConcurrencyCase) { (s, obs) =>
      val trace = Machine.run(s, obs)
      val accepted = trace.events.collect { case RunEvent.ToolExecutionStarted(c, _) => c }
      trace.state.executions.map(_.command) == accepted
    }

  property(
    "once the run finishes, no execution is Running: each was cancel-requested, abandoned or terminated"
  ):
    forAll(genConcurrencyCase) { (s, obs) =>
      val state = Machine.run(s, obs).state
      !state.isFinished || !state.executions.exists(_.status == ExecutionStatus.Running)
    }

  property("an unknown outcome is settled only by a known one; an unknown termination leaves it unresolved"):
    forAll(genConcurrencyCase) { (s, obs) =>
      val state = Machine.run(s, obs).state
      state.lateSettlements.forall(l => !l.outcome.isInstanceOf[ToolOutcome.Unknown]) &&
      state.unknownOutcomes.forall { u =>
        state.lateSettlements.exists(_.command == u.command) ||
        u.effect == ToolEffect.ReadOnly || state.unresolvedSideEffects.contains(u)
      }
    }

  property("an abandoned execution is unknown, and frees its slot only by terminating"):
    forAll(genConcurrencyCase) { (s, obs) =>
      stepsOf(obs, s).forall { case (before, o, t) =>
        val abandonedNow = t.state.abandonedRunning.map(_.command).toSet
        abandonedNow.forall(c => t.state.unknownOutcomes.exists(_.command == c)) &&
        before.abandonedRunning.forall { e =>
          abandonedNow.contains(e.command) || (o match
            case ToolFinished(c, _) => c == e.command
            case _ => false)
        }
      }
    }

  property("an execution slot is released only by the outcome of the tool that held it"):
    forAll(genConcurrencyCase) { (s, obs) =>
      stepsOf(obs, s).forall { case (before, o, t) =>
        val issued = t.commands.count(_.isInstanceOf[Command.ExecuteTool])
        (before.phase, t.state.phase) match
          case (Phase.AwaitingTools(b0), Phase.AwaitingTools(b1)) if issued > 0 =>
            val freed = b0.count(_.isInstanceOf[BatchEntry.Executing]) + issued -
              b1.count(_.isInstanceOf[BatchEntry.Executing])
            // New executions start only into slots freed by this observation, or already free.
            o match
              case _: ToolFinished | _: ToolPreparationFailed => freed <= 1
              case _ => freed == 0
          case _ => true
      }
    }

  property("tool results reach the transcript in the model's call order, whatever order they finish in"):
    forAll(genConcurrencyCase) { (s, obs) =>
      val transcript = Machine.run(s, obs).state.transcript
      transcript.indices.forall { i =>
        transcript(i) match
          case Message.Assistant(_, calls) if calls.nonEmpty =>
            val results = transcript.drop(i + 1).takeWhile(_.isInstanceOf[Message.ToolResult])
            results.isEmpty || results.collect { case r: Message.ToolResult => r.callId } == calls.map(_.id)
          case _ => true
      }
    }

  property("a call still queued when the run finishes is never executed"):
    forAll(genConcurrencyCase) { (s, obs) =>
      val ts = stepsOf(obs, s)
      ts.indexWhere(_._3.state.isFinished) match
        case -1 => true
        case i =>
          val queued = ts(i)._1.phase match
            case Phase.AwaitingTools(batch) => batch.collect { case BatchEntry.Queued(c) => c.id }.toSet
            case _ => Set.empty
          val executedAfter =
            ts.drop(i).flatMap(_._3.commands).collect { case Command.ExecuteTool(_, c) => c.id }
          executedAfter.forall(id => !queued.contains(id))
    }

  property("ToolStarted is accepted at most once per command, and only for a requested, unfinished tool"):
    forAll(genAny) { obs =>
      val trace = Machine.run(spec, obs)
      val started = trace.events.collect { case RunEvent.ToolExecutionStarted(c, _) => c }
      val requested = trace.commands.collect { case Command.ExecuteTool(c, _) => c }.toSet
      started.distinct == started && started.forall(requested.contains)
    }

  property("after the finish the execution record is frozen; only settlement accounting may grow"):
    forAll(genAny) { obs =>
      stepsOf(obs).forall { case (before, _, t) =>
        !before.isFinished || {
          val (b, a) = (before, t.state)
          a.phase == b.phase && a.transcript == b.transcript && a.ledger == b.ledger && a.modelCalls == b.modelCalls &&
          a.toolCalls == b.toolCalls && a.unknownOutcomes == b.unknownOutcomes &&
          a.executions.map(_.command) == b.executions.map(_.command) &&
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

  // ---- policies and approval (ADR-0013) ----

  property("a tool whose policy is Deny never produces an ExecuteTool"):
    forAll(genPolicyCase) { (s, obs) =>
      Machine.run(s, obs).commands.forall {
        case Command.ExecuteTool(_, call) => !policyOf(s, call).contains(ToolPolicy.Deny)
        case _ => true
      }
    }

  property("an approval-required tool executes only on an applied approval of the exact call it requested"):
    forAll(genPolicyCase) { (s, obs) =>
      val steps = stepsOf(obs, s)
      val requested: Map[CommandId, ToolCall] = steps
        .flatMap(_._3.commands)
        .collect { case Command.RequestApproval(id, call) => id -> call }
        .toMap
      steps.forall { case (before, o, t) =>
        t.commands.forall {
          case Command.ExecuteTool(_, call) if policyOf(s, call).contains(ToolPolicy.RequireApproval) =>
            // Backed by a recorded approval of exactly this call, for a request that named it.
            val backed = t.state.approvals.exists {
              case ApprovalRecord(a, `call`, ApprovalResult.Decided(ApprovalDecision.Approved)) =>
                requested.get(a).contains(call)
              case _ => false
            }
            // And issued either by that approval itself (the request was pending), or from the queue, which
            // an approval-required call enters only through its approval (checked below).
            val issuedNow = o match
              case ApprovalDecided(a, `call`, ApprovalDecision.Approved) =>
                before.phase match
                  case Phase.AwaitingTools(batch) => batch.contains(BatchEntry.AwaitingApproval(a, call))
                  case _ => false
              case _ => false
            val fromQueue = before.phase match
              case Phase.AwaitingTools(batch) => batch.contains(BatchEntry.Queued(call))
              case _ => false
            backed && (issuedNow || fromQueue)
          case _ => true
        } && (t.state.phase match
          // Every queued approval-required call has an applied approval.
          case Phase.AwaitingTools(batch) =>
            batch.forall {
              case BatchEntry.Queued(call) if policyOf(s, call).contains(ToolPolicy.RequireApproval) =>
                t.state.approvals.exists {
                  case ApprovalRecord(_, `call`, ApprovalResult.Decided(ApprovalDecision.Approved)) => true
                  case _ => false
                }
              case _ => true
            }
          case _ => true)
      }
    }

  property("a denied call is never executed, and no request is decided twice"):
    forAll(genPolicyCase) { (s, obs) =>
      val trace = Machine.run(s, obs)
      val deniedCalls = trace.state.approvals.collect {
        case ApprovalRecord(_, call, ApprovalResult.Decided(_: ApprovalDecision.Denied)) => call.id
        case ApprovalRecord(_, call, _: ApprovalResult.Unavailable) => call.id
      }.toSet
      val executed = trace.commands.collect { case Command.ExecuteTool(_, call) => call.id }
      val decided = trace.state.approvals.map(_.command)
      executed.forall(id => !deniedCalls.contains(id)) && decided.distinct == decided
    }

  property("each approval request yields at most one ExecuteTool, and only for the call it named"):
    forAll(genPolicyCase) { (s, obs) =>
      val trace = Machine.run(s, obs)
      val approvedExecutions = trace.commands.collect {
        case Command.ExecuteTool(_, call) if policyOf(s, call).contains(ToolPolicy.RequireApproval) => call
      }
      val approved = trace.state.approvals.collect {
        case ApprovalRecord(_, call, ApprovalResult.Decided(ApprovalDecision.Approved)) => call
      }
      // An approved call may still be queued for a slot when the run finishes, and then never runs. Every
      // execution is backed by a distinct approval of that exact call; a run that completes executes them all.
      val backed =
        approvedExecutions.distinct == approvedExecutions && approvedExecutions.toSet.subsetOf(approved.toSet)
      val complete = !trace.state.outcome.exists(_.isInstanceOf[Outcome.Succeeded]) ||
        approvedExecutions.toSet == approved.toSet
      backed && complete
    }

  property("an ignored approval decision changes nothing and issues nothing"):
    forAll(genPolicyCase) { (s, obs) =>
      stepsOf(obs, s).forall { case (before, _, t) =>
        !t.events.exists(_.isInstanceOf[RunEvent.ApprovalIgnored]) ||
        (t.state == before && t.commands.isEmpty && t.events.size == 1)
      }
    }

  property("with the halt policy, the first denial stops the run in that same transition"):
    forAll(genPolicyCase) { (s, obs) =>
      s.onDenial == DenialPolicy.ReportToModel || stepsOf(obs, s).forall { case (_, _, t) =>
        !t.events.exists(_.isInstanceOf[RunEvent.ToolDenied]) || (t.state.outcome match
          case Some(Outcome.Stopped(_: StopReason.ToolDenied)) =>
            !t.commands
              .exists(c => c.isInstanceOf[Command.ExecuteTool] || c.isInstanceOf[Command.RequestApproval])
          case _ => false)
      }
    }

  test("the policy generator reaches every approval path"):
    val traces = sampleOf(1500, genPolicyCase).map((s, obs) => Machine.run(s, obs))
    val events = traces.flatMap(_.events)
    assert(events.exists(_.isInstanceOf[RunEvent.ApprovalGranted]), "no approval granted")
    assert(events.exists(_.isInstanceOf[RunEvent.ToolDenied]), "no denial")
    assert(events.exists(_.isInstanceOf[RunEvent.ApprovalUnavailable]), "no unavailable approval")
    assert(
      events.exists {
        case RunEvent.ApprovalIgnored(_, r) => r.contains("different call")
        case _ => false
      },
      "no tampered decision"
    )
    assert(
      events.exists {
        case RunEvent.ApprovalIgnored(_, r) => r.contains("already decided")
        case _ => false
      },
      "no duplicate decision"
    )
    assert(traces.exists(_.state.outcome.exists(_.isInstanceOf[Outcome.Stopped])), "no stop")
    assert(
      traces.exists(_.state.outcome.exists {
        case Outcome.Stopped(_: StopReason.ToolDenied) => true; case _ => false
      }),
      "no halting denial"
    )
    assert(
      traces.exists(_.state.phase match
        case Phase.Finished(_, aborted) => aborted.exists(_.isInstanceOf[InFlight.Approval])
        case _ => false),
      "no run finished while awaiting approval"
    )

  test("the concurrency generator reaches full slots, queued calls, and runs that finish with calls queued"):
    val runs = sampleOf(500, genConcurrencyCase)
    val states = runs.flatMap((s, obs) => stepsOf(obs, s).map(t => (s, t._1)))
    def queued(st: RunState) = st.phase match
      case Phase.AwaitingTools(batch) => batch.exists(_.isInstanceOf[BatchEntry.Queued])
      case _ => false
    assert(states.exists((_, st) => queued(st)))
    assert(states.exists { (s, st) =>
      st.phase match
        case Phase.AwaitingTools(b) =>
          b.count(_.isInstanceOf[BatchEntry.Executing]) == s.budget.maxConcurrentTools
        case _ => false
    })
    assert(
      runs.exists((s, obs) => stepsOf(obs, s).exists((before, _, t) => queued(before) && t.state.isFinished))
    )

  test("the lifecycle generator reaches every execution state, during and after the run"):
    val runs = sampleOf(500, genConcurrencyCase)
    val finals = runs.map((s, obs) => Machine.run(s, obs).state)
    val all = runs.flatMap((s, obs) => stepsOf(obs, s).map(_._3.state))
    def reached(p: RunState => Boolean, what: String) = assert(all.exists(p), what)
    reached(
      _.executions.exists(_.status == ExecutionStatus.CancelRequested(UnknownReason.TimedOut)),
      "timed out"
    )
    reached(st => !st.isFinished && st.abandonedRunning.nonEmpty, "abandoned during the run")
    reached(st => st.isFinished && st.abandonedRunning.nonEmpty, "abandoned after the finish")
    assert(
      runs.exists((s, obs) =>
        stepsOf(obs, s).exists((b, _, t) =>
          b.abandonedRunning.nonEmpty && t.events.exists(_.isInstanceOf[RunEvent.ToolTerminated])
        )
      ),
      "an abandoned tool terminating during the run"
    )
    assert(finals.exists(_.lateSettlements.nonEmpty), "late settlement")

  test("the budgeted generator hits every enforceable limit"):
    val outcomes =
      sampleOf(500, genBudgetedRun).flatMap((s, obs) => Machine.run(s, obs).state.outcome)
    BudgetLimit.values.foreach { limit =>
      assert(outcomes.contains(Outcome.Stopped(StopReason.BudgetExhausted(limit))), s"never hit $limit")
    }

  test("the run generator reaches the interesting states (guards against a vacuous generator)"):
    val samples = sampleOf(500, genRun(60)).map(obs => Machine.run(spec, obs).state)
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
