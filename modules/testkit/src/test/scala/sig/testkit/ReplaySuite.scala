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
 * Replay of journals recorded by the real interpreter (increment 9), under `TestControl`: generated scripts
 * with random latencies, approvals, timeouts and cancellations replay to the identical trace.
 */
class ReplaySuite extends CatsEffectSuite:

  final case class Work(id: String, millis: Int, approve: Boolean, stubborn: Boolean = false)
      derives Codec.AsObject

  private val schema = Json.obj("type" -> "object".asJson)
  private val hello = Vector(Message.User("Go."))

  /** A stubborn body ignores cancellation, so Sig abandons it and records its termination later. */
  private def body(invoked: Ref[IO, Int])(w: Work): IO[String] =
    val sleep = IO.sleep(w.millis.millis)
    invoked.update(_ + 1) *> (if w.stubborn then IO.uncancelable(_ => sleep) else sleep).as(w.id)

  /** Tools whose bodies count their invocations, so tests can show replay invokes none. */
  private def tools(invoked: Ref[IO, Int], writePolicy: ToolPolicy) = Vector(
    Tool.readOnly[IO, Work, String]("read", "reads", schema)(body(invoked)).withTimeout(700.millis),
    Tool
      .sideEffecting[IO, Work, String]("write", "writes", schema)(body(invoked))
      .withPolicy(writePolicy)
      .withTimeout(900.millis)
  )

  /** Decides from the call's own arguments, after a random-looking delay. */
  private val approver: Approver[IO] = Approver(request =>
    val work = request.call.arguments.as[Work].toOption
    IO.sleep(work.fold(0)(_.millis / 3).millis)
      .as(
        if work.exists(_.approve) then ApprovalDecision.Approved else ApprovalDecision.Denied("no")
      )
  )

  private def call(w: Work, tool: String) = ToolCall(CallId(w.id), ToolName(tool), w.asJson)

  /** A random script: tool batches, then an answer; chunks arrive with random delays. */
  private def script(rnd: Random): Vector[Reply] =
    val batches = (1 to 1 + rnd.nextInt(3)).toVector.map { step =>
      val calls = (1 to 1 + rnd.nextInt(4)).toVector.map { n =>
        val w = Work(s"s$step-c$n", 50 + rnd.nextInt(1200), rnd.nextInt(4) != 0, rnd.nextInt(4) == 0)
        call(w, if rnd.nextBoolean() then "read" else "write")
      }
      Reply.toolCalls("Working. ", calls*).withChunkDelay(rnd.nextInt(80).millis)
    }
    batches :+ Reply.text("All done now.").withChunkDelay(rnd.nextInt(80).millis)

  private def agent(model: ChatModel[IO], invoked: Ref[IO, Int], refundPolicy: ToolPolicy) =
    Agent
      .of[IO](
        model,
        tools(invoked, refundPolicy),
        Some(approver),
        budget = Budget.default.copy(maxConcurrentTools = 2)
      )
      .fold(e => throw e, identity)

  private final case class Recorded(spec: AgentSpec, result: RunResult, settled: RunResult, invoked: Int)

  /** Runs one generated script, cancelling at a random moment in about a third of the runs. */
  private def record(seed: Long): IO[Recorded] =
    val rnd = Random(seed)
    val replies = script(rnd)
    val cancelAt = Option.when(rnd.nextInt(3) == 0)((200 + rnd.nextInt(3000)).millis)
    val program =
      for
        invoked <- Ref[IO].of(0)
        model <- ScriptedModel[IO](replies*)
        a = agent(model, invoked, ToolPolicy.RequireApproval)
        both <- SigRuntime.resource[IO](RuntimeConfig.default.copy(cancelGrace = 300.millis)).use { rt =>
          rt.start(a, hello).use { h =>
            cancelAt.traverse_(t => (IO.sleep(t) *> h.cancel).start) *> (h.result, h.settled).tupled
          }
        }
        count <- invoked.get
      yield Recorded(a.spec, both._1, both._2, count)
    TestControl.executeEmbed(program)

  private val seeds = (1L to 200L).toVector

  test("journals of generated runs replay to the identical trace, directly and from JSON"):
    seeds.traverse(record).map { runs =>
      runs.zip(seeds).foreach { (r, seed) =>
        for result <- Vector(r.result, r.settled) do
          assertEquals(Replay.run(r.spec, result.journal), Right(result.trace), s"seed $seed")
          val restored = decode[Journal](result.journal.asJson.noSpaces)
          assertEquals(restored, Right(result.journal), s"seed $seed")
      }
      // The generated runs reach the cases that matter.
      val outcomes = runs.map(_.result.outcome)
      val events = runs.flatMap(_.settled.events)
      assert(outcomes.exists(_.isInstanceOf[Outcome.Cancelled]), "no cancelled run")
      assert(outcomes.exists(_.isInstanceOf[Outcome.Succeeded]), "no successful run")
      assert(events.exists(_.isInstanceOf[RunEvent.ToolDenied]), "no denial")
      assert(events.exists(_.isInstanceOf[RunEvent.ToolCancellationRequested]), "no timeout")
      assert(
        runs.exists(r => r.settled.journal.size > r.result.journal.size),
        "no settlement after the finish"
      )
      assert(runs.exists(r => completionOrder(r.result) != callOrder(r.result)), "no out-of-order completion")
    }

  private def callOrder(r: RunResult): Vector[CommandId] =
    r.commands.collect { case Command.ExecuteTool(id, _) => id }.filter(completionOrder(r).contains)

  private def completionOrder(r: RunResult): Vector[CommandId] =
    r.observations.collect { case Observation.ToolFinished(id, _) => id }

  test("chunks, parallel completions and a cancel replay in exactly the recorded order"):
    val program =
      for
        invoked <- Ref[IO].of(0)
        model <- ScriptedModel[IO](
          Reply
            .toolCalls(
              "Checking three things. ",
              call(Work("a", 600, true), "read"),
              call(Work("b", 100, true), "read"),
              call(Work("c", 5000, true), "read")
            )
            .withChunkDelay(30.millis)
        )
        a = agent(model, invoked, ToolPolicy.RequireApproval)
        result <- SigRuntime
          .resource[IO]()
          .use(_.start(a, hello).use(h => (IO.sleep(900.millis) *> h.cancel).start *> h.result))
      yield (a.spec, result)
    TestControl.executeEmbed(program).map { (spec, result) =>
      val order = result.observations.collect {
        case Observation.ModelChunkReceived(_, ModelChunk.Text(_)) => "text"
        case Observation.ModelChunkReceived(_, _: ModelChunk.ToolCallChunk) => "call"
        case Observation.ToolFinished(_, ToolOutcome.Succeeded(id)) => s"done ${id.noSpaces}"
        case _: Observation.ToolTimedOut => "timeout"
        case _: Observation.CancelRequested => "cancel"
      }
      // All chunks arrive first; b finishes before a (parallel, out of call order); c is still running when the
      // cancel arrives at 900 ms.
      assertEquals(
        order,
        Vector("text", "text", "text", "call", "call", "call", "done \"b\"", "done \"a\"", "cancel")
      )
      assertEquals(Replay.run(spec, result.journal), Right(result.trace))
    }

  test("an unknown outcome replays as unknown, and replay invokes no tool body"):
    val program =
      for
        invoked <- Ref[IO].of(0)
        model <- ScriptedModel[IO](Reply.toolCalls("", call(Work("w", 5000, true), "write")))
        a = agent(model, invoked, ToolPolicy.Auto)
        result <- SigRuntime.resource[IO]().use(_.runToEnd(a, hello))
        before <- invoked.get
        replayed = Replay.run(a.spec, result.journal)
        after <- invoked.get
      yield (result, replayed, before, after)
    TestControl.executeEmbed(program).map { (result, replayed, before, after) =>
      assertEquals(before, 1)
      assertEquals(after, 1)
      assertEquals(replayed.map(_.state.unknownOutcomes.map(_.reason)), Right(Vector(UnknownReason.TimedOut)))
      assertEquals(replayed.map(_.state.outcome), Right(Some(result.outcome)))
    }

  test("replaying with a changed agent fails with a divergence, and says where"):
    val program =
      for
        invoked <- Ref[IO].of(0)
        model <- ScriptedModel[IO](
          Reply.toolCalls("", call(Work("w", 10, true), "write")),
          Reply.text("Done.")
        )
        recorded = agent(model, invoked, ToolPolicy.Auto)
        result <- SigRuntime.resource[IO]().use(_.runToEnd(recorded, hello))
        changed = agent(model, invoked, ToolPolicy.RequireApproval)
      yield Replay.run(changed.spec, result.journal)
    TestControl.executeEmbed(program).map {
      case Left(ReplayError.Divergence(1L, _: Observation.Started, _, Vector(_: Command.CallModel))) => ()
      case other => fail(s"expected a divergence at entry 1, got $other")
    }
