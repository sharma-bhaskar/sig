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

package sig.runtime

import cats.effect.{Deferred, IO, Ref}
import cats.effect.std.Supervisor
import cats.syntax.all.*
import fs2.Stream
import io.circe.{Codec, Json}
import munit.CatsEffectSuite
import sig.machine.*
import sig.model.*

/**
 * The execution-start boundary (ARCHITECTURE.md section 4.4) is the sequencer's acceptance of `ToolStarted`.
 * These tests place a cancel, or an interpreter failure, on each side of it.
 */
class StartBoundarySuite extends CatsEffectSuite:

  final case class Q(q: String) derives Codec.AsObject

  private val hello = Vector(Message.User("hi"))
  private def call(id: String, tool: String) =
    ToolCall(CallId(id), ToolName(tool), Json.obj("q" -> Json.fromString(id)))
  private val refundCall = call("c1", "refund")
  private val lookupCall = call("c2", "lookup")

  /** Command 1 is the model call; the batch's tools are 2, 3, ... in the model's order. */
  private val refundCmd = CommandId(2)
  private val lookupCmd = CommandId(3)

  private def model(calls: ToolCall*): ChatModel[IO] = _ =>
    Stream.emits(calls.map(c => ModelStreamEvent.Chunk(ModelChunk.ToolCallChunk(c)))) ++
      Stream.emit(ModelStreamEvent.Completed(None))

  private final case class Fixture(agent: Agent[IO], refunds: Ref[IO, Int], refundStarted: Deferred[IO, Unit])

  private def fixture(calls: ToolCall*): IO[Fixture] =
    (Ref[IO].of(0), Deferred[IO, Unit]).mapN { (refunds, refundStarted) =>
      val refund = Tool
        .sideEffecting[IO, Q, String]("refund", "d", Json.obj())(_ =>
          refunds.update(_ + 1) *> refundStarted.complete(()) *> IO.never
        )
        .withPolicy(ToolPolicy.Auto)
      val lookup = Tool.readOnly[IO, Q, String]("lookup", "d", Json.obj())(_ => IO.never)
      val agent = Agent.of[IO](model(calls*), Vector(refund, lookup)).fold(sys.error, identity)
      Fixture(agent, refunds, refundStarted)
    }

  private def run(f: Fixture, hooks: Interpreter.Hooks[IO])(act: RunHandle[IO] => IO[Unit]) =
    Supervisor[IO](await = false).use { tools =>
      Interpreter
        .start(f.agent, hello, RuntimeConfig.default, tools, hooks)
        .use(h => act(h) *> h.result.attempt)
    }

  private def noDispatchHook: Command => Option[IO[Unit]] = _ => None

  test("cancel accepted before the start: issued but never started, never run, nothing unknown"):
    for
      f <- fixture(refundCall)
      reached <- Deferred[IO, Unit]
      hooks = Interpreter.Hooks[IO](
        noDispatchHook,
        beforeStartRequest = cmd => Option.when(cmd == refundCmd)(reached.complete(()) *> IO.never)
      )
      result <- run(f, hooks)(h => reached.get *> h.cancel)
      runs <- f.refunds.get
    yield
      val r = result.fold(e => fail(s"unexpected $e"), identity)
      assertEquals(r.outcome, Outcome.Cancelled(CancelSource.Caller))
      assert(r.commands.contains(Command.ExecuteTool(refundCmd, refundCall)), "the command was issued")
      assert(!r.observations.contains(Observation.ToolStarted(refundCmd)), "but its start was never accepted")
      assertEquals(runs, 0)
      assertEquals(r.state.unknownOutcomes, Vector.empty)
      assertEquals(
        r.state.phase,
        Phase.Finished(
          Outcome.Cancelled(CancelSource.Caller),
          Vector(InFlight.ToolExecution(refundCmd, refundCall, started = false))
        )
      )

  test("cancel after the start was accepted: counted as started and unknown, even if the body never ran"):
    for
      f <- fixture(refundCall)
      reached <- Deferred[IO, Unit]
      hooks = Interpreter.Hooks[IO](
        noDispatchHook,
        beforeBody = cmd => Option.when(cmd == refundCmd)(reached.complete(()) *> IO.never)
      )
      result <- run(f, hooks)(h => reached.get *> h.cancel)
      runs <- f.refunds.get
    yield
      val r = result.fold(e => fail(s"unexpected $e"), identity)
      assert(r.observations.contains(Observation.ToolStarted(refundCmd)))
      // The conservative side of the boundary: the body did not run, but Sig cannot know that from the
      // record, so it reports the outcome as unknown rather than claim nothing happened.
      assertEquals(runs, 0)
      assertEquals(
        r.state.unknownOutcomes,
        Vector(UnknownOutcome(refundCmd, refundCall, ToolEffect.SideEffecting, UnknownReason.AbortedInFlight))
      )

  test("cancel while the body runs: started, ran once, unknown, never repeated"):
    for
      f <- fixture(refundCall)
      result <- run(f, Interpreter.Hooks.none)(h => f.refundStarted.get *> h.cancel)
      runs <- f.refunds.get
    yield
      val r = result.fold(e => fail(s"unexpected $e"), identity)
      assertEquals(runs, 1)
      assertEquals(r.state.unresolvedSideEffects.map(_.call), Vector(refundCall))
      assertEquals(r.commands.count(_.isInstanceOf[Command.ExecuteTool]), 1)

  test("an interpreter failure keeps every started tool unresolved; side effects are singled out"):
    for
      f <- fixture(refundCall, lookupCall)
      hooks = Interpreter.Hooks[IO](
        noDispatchHook,
        // The lookup's launcher fails once the refund is running, after the lookup's own start was accepted.
        beforeBody = cmd =>
          Option.when(cmd == lookupCmd)(
            f.refundStarted.get *> IO.raiseError(IllegalStateException("injected"))
          )
      )
      result <- run(f, hooks)(_ => IO.unit)
    yield result match
      case Left(failure: InterpreterFailure) =>
        assertEquals(failure.partial.state.outcome, None)
        assertEquals(
          failure.unresolved.map(u => (u.call, u.effect)).toSet,
          Set(refundCall -> ToolEffect.SideEffecting, lookupCall -> ToolEffect.ReadOnly)
        )
        assertEquals(failure.unresolvedSideEffects.map(_.call), Vector(refundCall))
        assert(failure.unresolved.forall(_.reason == UnknownReason.AbortedInFlight))
      case other => fail(s"expected an InterpreterFailure, got $other")
