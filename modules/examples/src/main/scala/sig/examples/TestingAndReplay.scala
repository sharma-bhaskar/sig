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

package sig.examples

import cats.effect.{IO, IOApp}
import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*
import sig.machine.*
import sig.model.*
import sig.runtime.*
import sig.testkit.{Reply, ScriptedApprover, ScriptedModel}

/** Offline testing and replay. Run with `sbt "examples/runMain sig.examples.TestingAndReplay"`. */
object TestingAndReplay extends IOApp.Simple:

  val refund: Tool[IO, Json, String] =
    Tool.sideEffecting[IO, Json, String]("refund", "Refund an order", Json.obj())(_ => IO.pure("R-1"))

  def run: IO[Unit] = SigRuntime
    .resource[IO]()
    .use { runtime =>
      // snippet:testing
      for
        // A scripted model: each reply answers one model call, and can check what it was asked.
        model <- ScriptedModel[IO](
          Reply.toolCall("c1", "refund", Json.obj("orderId" -> "A-17".asJson)),
          Reply
            .text("Refunded.")
            .expecting("the refund result")(_.request.messages.exists {
              case Message.ToolResult(_, _, ToolResultContent.Output(_)) => true
              case _ => false
            })
        )
        approver <- ScriptedApprover[IO](ApprovalDecision.Approved) // answers approval requests in order
        agent <- IO.fromEither(Agent.of[IO](model, Vector(refund), Some(approver)))
        result <- runtime.runToEnd(agent, Vector(Message.User("Refund A-17.")))
        _ <- model.assertExhausted // every scripted reply was used
        asked <- approver.requests // exactly what the approver was shown
      yield
        assert(result.outcome == Outcome.Succeeded("Refunded."))
        assert(asked.map(_.call.name) == Vector(ToolName("refund")))

        // Replay: the journal reproduces the run exactly, with no model, tool, approver or clock, and checks
        // that the agent still issues the same commands at every step.
        assert(Replay.run(agent.spec, result.journal).exists(_ == result.trace))
        // The journal is plain JSON, so it can be stored and replayed later.
        val stored = result.journal.asJson.noSpaces
        assert(decode[Journal](stored).flatMap(Replay.run(agent.spec, _)).exists(_ == result.trace))
      // end:testing
    }
    .flatMap(_ => IO.println("Scripted run, approval and replay all checked."))
