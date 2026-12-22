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
import cats.syntax.all.*
import io.circe.Json
import sig.machine.*
import sig.model.*
import sig.runtime.*
import sig.testkit.{Reply, ScriptedModel}

import scala.concurrent.duration.*

/** Budgets and cancellation. Run with `sbt "examples/runMain sig.examples.BudgetsAndCancellation"`. */
object BudgetsAndCancellation extends IOApp.Simple:

  val slowSearch: Tool[IO, Json, String] =
    Tool.readOnly[IO, Json, String]("search", "A slow search", Json.obj())(_ => IO.sleep(1.hour).as("found"))

  def run: IO[Unit] =
    for
      model <- ScriptedModel[IO](Reply.toolCall("s1", "search", Json.obj()))
      // snippet:budgets
      agent <- IO.fromEither(
        Agent.of[IO](
          model,
          Vector(slowSearch),
          budget = Budget.default.copy(
            maxModelCalls = 4, // model calls, retries included
            maxToolCalls = 8, // tool executions
            maxConcurrentTools = 2, // parallel tool bodies in this run
            deadline = 30.seconds, // wall time for the whole run
            maxTotalTokens = Some(20000L) // observed usage, or Sig's estimate when the provider reports none
          )
        )
      )
      // end:budgets
      outcome <- SigRuntime
        .resource[IO](RuntimeConfig.default.copy(cancelGrace = 2.seconds))
        .use { runtime =>
          // snippet:cancellation
          runtime.start(agent, Vector(Message.User("Search for it."))).use { run =>
            for
              _ <- (IO.sleep(500.millis) *> run.cancel).start // e.g. the user pressed stop
              result <- run.result // completes within cancelGrace for a cooperative tool
              _ <- run.settled // completes once every tool the run started has terminated
            yield result.outcome
          }
          // end:cancellation
        }
      _ <- IO.println(s"Outcome: $outcome")
      _ <- IO
        .raiseError(IllegalStateException(s"unexpected $outcome"))
        .whenA(outcome != Outcome.Cancelled(CancelSource.Caller))
    yield ()
