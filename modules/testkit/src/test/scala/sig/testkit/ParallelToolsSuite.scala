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

package sig.testkit

import cats.effect.{IO, Ref}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import io.circe.{Codec, Json}
import io.circe.parser.decode
import io.circe.syntax.*
import munit.CatsEffectSuite
import sig.machine.*
import sig.model.*
import sig.runtime.*

import scala.concurrent.duration.*
import scala.util.Random

/**
 * Bounded parallel tool execution and per-tool timeouts (increment 7), end to end with the scripted model and
 * harmless in-memory tools. Every test runs under `TestControl`, so time is virtual and schedules are
 * deterministic.
 */
class ParallelToolsSuite extends CatsEffectSuite:

  final case class Work(id: String, millis: Long, mode: String) derives Codec.AsObject
  final case class Done(id: String) derives Codec.AsObject

  private val schema = Json.obj("type" -> "object".asJson)
  private val hello = Vector(Message.User("Do the work."))

  private def work(callId: String, millis: Long, mode: String = "ok", tool: String = "work"): ToolCall =
    ToolCall(CallId(callId), ToolName(tool), Work(callId, millis, mode).asJson)

  /**
   * Records what tool bodies do: how many run at once, which ran, when each started, and the order in which
   * they finished. `mode` is "ok", "fail" (a clean `ToolError`), "crash" (an unexpected exception) or
   * "stubborn" (the sleep cannot be interrupted).
   */
  private final class Probe(
      active: Ref[IO, Int],
      val peak: Ref[IO, Int],
      val started: Ref[IO, Vector[(String, FiniteDuration)]],
      val finished: Ref[IO, Vector[String]]
  ):
    private def body(w: Work): IO[Done] =
      val enter = active.updateAndGet(_ + 1).flatMap(n => peak.update(_.max(n))) *>
        IO.monotonic.flatMap(t => started.update(_ :+ (w.id -> t)))
      val result = w.mode match
        case "fail" => IO.raiseError(ToolError(s"${w.id} was refused"))
        case "crash" => IO.raiseError(RuntimeException("boom"))
        case _ => IO.pure(Done(w.id))
      val run = IO.sleep(w.millis.millis) *> result <* finished.update(_ :+ w.id)
      IO.uncancelable(_ => enter) *>
        (if w.mode == "stubborn" then IO.uncancelable(_ => run) else run).guarantee(active.update(_ - 1))

    def readOnly(name: String = "work"): Tool[IO, Work, Done] =
      Tool.readOnly[IO, Work, Done](name, "Does some work", schema)(body)

    def sideEffecting(name: String): Tool[IO, Work, Done] =
      Tool.sideEffecting[IO, Work, Done](name, "Changes something", schema)(body)

    def ran: IO[Vector[String]] = started.get.map(_.map(_._1))

  private def probe: IO[Probe] =
    (
      Ref[IO].of(0),
      Ref[IO].of(0),
      Ref[IO].of(Vector.empty[(String, FiniteDuration)]),
      Ref[IO].of(Vector.empty[String])
    )
      .mapN(Probe(_, _, _, _))

  private def agent(
      model: ChatModel[IO],
      tools: Vector[Tool[IO, ?, ?]],
      maxConcurrent: Int,
      approver: Option[Approver[IO]] = None
  ): Agent[IO] =
    Agent
      .of[IO](model, tools, approver, None, Budget.default.copy(maxConcurrentTools = maxConcurrent))
      .fold(e => throw e, identity)

  private def virtual[A](program: SigRuntime[IO] => IO[A]): IO[A] =
    TestControl.executeEmbed(SigRuntime.resource[IO]().use(program))

  private def toolResults(call: ModelCall): Vector[Message.ToolResult] =
    call.request.messages.collect { case r: Message.ToolResult => r }

  private def finishOrder(result: RunResult): Vector[CommandId] = result.observations.collect {
    case Observation.ToolFinished(cmd, _) => cmd
  }

  /** Replays the journal, directly and after a JSON round trip, checking every recorded command. */
  private def assertReplays(a: Agent[IO], result: RunResult): Unit =
    assertEquals(Replay.run(a.spec, result.journal), Right(result.trace))
    val back = decode[Journal](result.journal.asJson.noSpaces).fold(throw _, identity)
    assertEquals(back, result.journal)
    assertEquals(Replay.run(a.spec, back), Right(result.trace))

  /** At no point of the event record are more tool bodies started and unfinished than `limit`. */
  private def maxOutstanding(result: RunResult): Int =
    result.events
      .scanLeft(0) {
        case (n, _: RunEvent.ToolExecutionStarted) => n + 1
        case (n, _: RunEvent.ToolFinished) => n - 1
        case (n, _) => n
      }
      .max

  // ---- the concurrency bound ----

  test("concurrency never exceeds the configured maximum, and is fully used"):
    val calls = (1 to 7).map(i => work(s"c$i", 1000))
    val runs = (1 to 4).toList.traverse { limit =>
      virtual { rt =>
        for
          p <- probe
          model <- ScriptedModel[IO](Reply.toolCalls("", calls*), Reply.text("done"))
          a = agent(model, Vector(p.readOnly()), limit)
          t0 <- IO.monotonic
          result <- rt.runToEnd(a, hello)
          t1 <- IO.monotonic
          peak <- p.peak.get
        yield (limit, peak, maxOutstanding(result), t1 - t0, result.outcome)
      }
    }
    runs.map(_.foreach { (limit, peak, outstanding, elapsed, outcome) =>
      assertEquals(peak, limit, s"limit $limit")
      assertEquals(outstanding, limit, s"limit $limit")
      // 7 one-second tools in waves of `limit`.
      assertEquals(elapsed, (math.ceil(7.0 / limit).toLong).seconds, s"limit $limit")
      assertEquals(outcome, Outcome.Succeeded("done"))
    })

  // ---- correlation and order ----

  test("results arriving out of order are correlated with their calls and reach the model in its order"):
    virtual { rt =>
      for
        p <- probe
        calls = Vector(work("c1", 4000), work("c2", 3000), work("c3", 2000), work("c4", 1000))
        model <- ScriptedModel[IO](Reply.toolCalls("", calls*), Reply.text("done"))
        a = agent(model, Vector(p.readOnly()), maxConcurrent = 4)
        result <- rt.runToEnd(a, hello)
        finished <- p.finished.get
        modelCalls <- model.calls
      yield
        assertEquals(finished, Vector("c4", "c3", "c2", "c1"))
        // The journal records the actual completion order ...
        val ids = result.commands.collect { case Command.ExecuteTool(id, _) => id }
        assertEquals(finishOrder(result), ids.reverse)
        // ... the conversation keeps the model's order, and each result belongs to its own call.
        val results = toolResults(modelCalls(1))
        assertEquals(results.map(_.callId.value), Vector("c1", "c2", "c3", "c4"))
        results.foreach(r =>
          assertEquals(r.content, ToolResultContent.Output(Done(r.callId.value).asJson), r.callId.value)
        )
        assertReplays(a, result)
    }

  test("one tool's failure does not corrupt another tool's result"):
    virtual { rt =>
      for
        p <- probe
        calls = Vector(work("c1", 3000), work("c2", 1000, "fail"), work("c3", 2000, "crash"), work("c4", 500))
        model <- ScriptedModel[IO](Reply.toolCalls("", calls*), Reply.text("done"))
        a = agent(model, Vector(p.readOnly()), maxConcurrent = 4)
        result <- rt.runToEnd(a, hello)
        modelCalls <- model.calls
      yield
        assertEquals(result.outcome, Outcome.Succeeded("done"))
        assertEquals(
          toolResults(modelCalls(1)).map(r => r.callId.value -> r.content),
          Vector(
            "c1" -> ToolResultContent.Output(Done("c1").asJson),
            "c2" -> ToolResultContent.Error("c2 was refused"),
            "c3" -> ToolResultContent.Error("tool 'work' failed: RuntimeException: boom"),
            "c4" -> ToolResultContent.Output(Done("c4").asJson)
          )
        )
        assertReplays(a, result)
    }

  // ---- approvals in mixed batches ----

  test("a mixed batch keeps its approval requirements while auto tools run in parallel"):
    virtual { rt =>
      for
        p <- probe
        approver <- ScriptedApprover[IO](ApprovalDecision.Approved, ApprovalDecision.Denied("too large"))
        calls = Vector(
          work("l1", 2000),
          work("r1", 1000, tool = "refund"),
          work("r2", 1000, tool = "refund"),
          work("l2", 2000)
        )
        model <- ScriptedModel[IO](Reply.toolCalls("", calls*), Reply.text("done"))
        a = agent(model, Vector(p.readOnly(), p.sideEffecting("refund")), maxConcurrent = 2, Some(approver))
        result <- rt.runToEnd(a, hello)
        ran <- p.ran
        peak <- p.peak.get
        requests <- approver.requests
        modelCalls <- model.calls
      yield
        assertEquals(requests.map(_.call.id.value), Vector("r1", "r2"))
        assertEquals(ran.toSet, Set("l1", "l2", "r1"), "the denied refund never ran")
        assert(peak <= 2)
        // The approved refund started only after its approval.
        val events = result.events
        val granted = events.indexWhere {
          case RunEvent.ApprovalGranted(_, c) => c.id.value == "r1"
          case _ => false
        }
        val r1Started = events.indexWhere {
          case RunEvent.ToolExecutionStarted(_, c) => c.id.value == "r1"
          case _ => false
        }
        assert(granted >= 0 && granted < r1Started)
        assert(!result.commands.exists {
          case Command.ExecuteTool(_, c) => c.id.value == "r2"
          case _ => false
        })
        assertEquals(
          toolResults(modelCalls(1)).map(r => r.callId.value -> r.content.getClass.getSimpleName),
          Vector("l1" -> "Output", "r1" -> "Output", "r2" -> "Denied", "l2" -> "Output")
        )
        assertReplays(a, result)
    }

  // ---- timeouts ----

  test("a timed-out read-only tool is reported to the model as unknown, and the run continues"):
    virtual { rt =>
      for
        p <- probe
        model <- ScriptedModel[IO](Reply.toolCalls("", work("c1", 10000)), Reply.text("I could not tell."))
        a = agent(model, Vector(p.readOnly().withTimeout(1.second)), maxConcurrent = 1)
        t0 <- IO.monotonic
        result <- rt.runToEnd(a, hello)
        t1 <- IO.monotonic
        modelCalls <- model.calls
      yield
        assertEquals(t1 - t0, 1.second)
        assertEquals(result.outcome, Outcome.Succeeded("I could not tell."))
        assertEquals(
          toolResults(modelCalls(1)).map(_.content),
          Vector(ToolResultContent.OutcomeUnknown(UnknownReason.TimedOut))
        )
        assertReplays(a, result)
    }

  test("a timed-out side effect halts the run as unresolved and is never retried"):
    virtual { rt =>
      for
        p <- probe
        model <- ScriptedModel[IO](Reply.toolCalls("", work("r1", 60000, tool = "refund")))
        refund = p.sideEffecting("refund").withPolicy(ToolPolicy.Auto).withTimeout(2.seconds)
        a = agent(model, Vector(refund), maxConcurrent = 1)
        result <- rt.runToEnd(a, hello)
        ran <- p.ran
      yield
        val call = work("r1", 60000, tool = "refund")
        assertEquals(
          result.outcome,
          Outcome.Stopped(
            StopReason.UnknownToolOutcome(call, ToolEffect.SideEffecting, UnknownReason.TimedOut)
          )
        )
        assertEquals(result.state.unresolvedSideEffects.map(_.call), Vector(call))
        assertEquals(ran, Vector("r1"))
        assertEquals(result.commands.count(_.isInstanceOf[Command.ExecuteTool]), 1)
        assertEquals(result.state.modelCalls, 1)
        assertReplays(a, result)
    }

  test(
    "a timed-out body that cannot be interrupted keeps its slot until it stops, and its real outcome counts"
  ):
    virtual { rt =>
      for
        p <- probe
        calls = Vector(work("c1", 5000, "stubborn"), work("c2", 500))
        model <- ScriptedModel[IO](Reply.toolCalls("", calls*), Reply.text("done"))
        a = agent(model, Vector(p.readOnly().withTimeout(1.second)), maxConcurrent = 1)
        result <- rt.runToEnd(a, hello)
        started <- p.started.get
        modelCalls <- model.calls
      yield
        // The second tool started when the first actually stopped (5s), not when it timed out (1s).
        assertEquals(started, Vector("c1" -> 0.seconds, "c2" -> 5.seconds))
        assertEquals(
          toolResults(modelCalls(1)).map(_.content),
          Vector(ToolResultContent.Output(Done("c1").asJson), ToolResultContent.Output(Done("c2").asJson))
        )
        assertReplays(a, result)
    }

  // ---- races ----

  test("cancellation racing a timeout: each side effect runs once and is unresolved once, whichever wins"):
    val outcomes = List(1999.millis, 2000.millis, 2001.millis).traverse { cancelAt =>
      virtual { rt =>
        for
          p <- probe
          model <- ScriptedModel[IO](Reply.toolCalls("", work("r1", 60000, tool = "refund")))
          refund = p.sideEffecting("refund").withPolicy(ToolPolicy.Auto).withTimeout(2.seconds)
          a = agent(model, Vector(refund), maxConcurrent = 1)
          result <- rt.start(a, hello).use(h => (IO.sleep(cancelAt) *> h.cancel).start *> h.result)
          ran <- p.ran
        yield
          assertEquals(ran, Vector("r1"), s"cancel at $cancelAt")
          assertEquals(result.state.unresolvedSideEffects.size, 1, s"cancel at $cancelAt")
          assertEquals(result.commands.count(_.isInstanceOf[Command.ExecuteTool]), 1)
          assertReplays(a, result)
          result.state.unresolvedSideEffects.head.reason
      }
    }
    outcomes.map(reasons =>
      assertEquals(reasons.head, UnknownReason.AbortedInFlight)
      assertEquals(reasons.last, UnknownReason.TimedOut)
    )

  test("randomized schedules: bodies run only after an accepted start, within the bound, and replay exactly"):
    val seeds = (1 to 200).toList
    seeds.traverse_ { seed =>
      val rnd = Random(seed)
      val limit = 1 + rnd.nextInt(3)
      val calls = (1 to 5).map(i =>
        work(s"c$i", 100L + rnd.nextInt(3000), Vector("ok", "ok", "fail", "stubborn")(rnd.nextInt(4)))
      )
      val cancelAt = rnd.nextInt(4000).millis
      val timeout = (500 + rnd.nextInt(3000)).millis
      virtual { rt =>
        for
          p <- probe
          model <- ScriptedModel[IO](Reply.toolCalls("", calls*), Reply.text("done"))
          a = agent(model, Vector(p.readOnly().withTimeout(timeout)), limit)
          result <- rt.start(a, hello).use(h => (IO.sleep(cancelAt) *> h.cancel).start *> h.result)
          ran <- p.ran
          peak <- p.peak.get
        yield
          val clue = s"seed $seed"
          val byId = result.commands.collect { case Command.ExecuteTool(id, c) => c.id.value -> id }.toMap
          val accepted = result.observations.collect { case Observation.ToolStarted(id) => id }.toSet
          // Soundness of the start boundary: no body ran without an accepted start.
          assert(ran.forall(id => byId.get(id).exists(accepted.contains)), clue)
          assert(peak <= limit, clue)
          assert(maxOutstanding(result) <= limit, clue)
          // Every accepted start is either answered or still unknown; nothing unstarted is unknown.
          val answered = finishOrder(result).toSet
          val unknown = result.state.unknownOutcomes.map(_.command).toSet
          assert(accepted.forall(id => answered.contains(id) || unknown.contains(id)), clue)
          assert(unknown.subsetOf(accepted), clue)
          assertReplays(a, result)
      }
    }
