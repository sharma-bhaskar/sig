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

import cats.effect.{Deferred, IO, Ref, Resource}
import cats.effect.std.Supervisor
import cats.syntax.all.*
import fs2.Stream
import io.circe.{Codec, Json}
import munit.CatsEffectSuite
import sig.machine.*
import sig.model.*

/** An interpreter that fails must still complete its result, stop its work and release its resources. */
class InterpreterFailureSuite extends CatsEffectSuite:

  final case class Q(q: String) derives Codec.AsObject

  private val hello = Vector(Message.User("hi"))
  private val lookupCall = ToolCall(CallId("c1"), ToolName("lookup"), Json.obj("q" -> Json.fromString("x")))
  private val refundCall = ToolCall(CallId("c2"), ToolName("refund"), Json.obj("q" -> Json.fromString("y")))

  /** A model that asks for a slow lookup and a refund in one batch. */
  private def model(open: Ref[IO, Int]): ChatModel[IO] = _ =>
    Stream.bracket(open.update(_ + 1))(_ => open.update(_ - 1)) >>
      Stream(
        ModelStreamEvent.Chunk(ModelChunk.ToolCallChunk(lookupCall)),
        ModelStreamEvent.Chunk(ModelChunk.ToolCallChunk(refundCall)),
        ModelStreamEvent.Completed(None)
      )

  test("a failure inside the interpreter completes the result with InterpreterFailure and stops all work"):
    for
      open <- Ref[IO].of(0)
      acquired <- Ref[IO].of(0)
      released <- Ref[IO].of(0)
      started <- Deferred[IO, Unit]
      lookup = Tool.readOnly[IO, Q, String]("lookup", "d", Json.obj())(_ =>
        Resource
          .make(acquired.update(_ + 1))(_ => released.update(_ + 1))
          .use(_ => started.complete(()) *> IO.never)
      )
      refund = Tool.sideEffecting[IO, Q, String]("refund", "d", Json.obj())(_ => IO.pure("done"))
      // The approval is given only once the lookup is running, so the failure below happens mid-tool.
      approver = Approver[IO](_ => started.get.as(ApprovalDecision.Approved))
      agent = Agent.of[IO](model(open), Vector(lookup, refund), Some(approver)).fold(sys.error, identity)
      // Fail when dispatching the refund's ExecuteTool, while the lookup is still running.
      hooks = Interpreter.Hooks[IO] {
        case Command.ExecuteTool(_, `refundCall`) => Some(IO.raiseError(IllegalStateException("injected")))
        case _ => None
      }
      outcome <- Supervisor[IO](await = false).use { tools =>
        Interpreter.start(agent, hello, RuntimeConfig.default, tools, hooks).use { h =>
          (h.events.compile.drain, h.result.attempt).tupled.map(_._2)
        }
      }
      counts <- (acquired.get, released.get, open.get).tupled
    yield
      outcome match
        case Left(failure: InterpreterFailure) =>
          assert(failure.getMessage.contains("injected"))
          // No outcome is invented: the partial state is unfinished and shows the lookup that had started.
          assertEquals(failure.partial.state.outcome, None)
          assert(failure.journal.exists(_.observation.isInstanceOf[Observation.ToolStarted]))
        case other => fail(s"expected an InterpreterFailure, got $other")
      assertEquals(counts, (1, 1, 0))
