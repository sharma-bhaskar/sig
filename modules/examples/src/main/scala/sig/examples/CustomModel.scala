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
import fs2.Stream
import io.circe.Json
import sig.machine.*
import sig.model.*
import sig.runtime.*

/**
 * Integrating a model: the `ChatModel` SPI. Run with `sbt "examples/runMain sig.examples.CustomModel"`.
 *
 * A real provider adapter calls an HTTP API here; this one is a local rule-based model, so the example runs
 * offline.
 */
object CustomModel extends IOApp.Simple:

  // snippet:custom-model
  /** What a non-streaming endpoint returns: text, complete tool calls and, if reported, token usage. */
  final case class Completion(text: String, toolCalls: Vector[ToolCall], usage: Option[Usage])

  /**
   * Adapts any non-streaming endpoint to Sig's streaming SPI. The contract: emit chunks, then exactly one
   * `Completed`; acquire per-call resources inside the stream; report known failures as `ModelCallException`;
   * never retry inside the stream (retries are the run's decision and count against its budget).
   */
  def fromCompletions(complete: ModelCall => IO[Completion]): ChatModel[IO] =
    new ChatModel[IO]:
      def stream(call: ModelCall): Stream[IO, ModelStreamEvent] =
        Stream.eval(complete(call)).flatMap { c =>
          Stream
            .emits(
              Option.when(c.text.nonEmpty)(ModelChunk.Text(c.text)).toVector ++
                c.toolCalls.map(ModelChunk.ToolCallChunk(_))
            )
            .map(ModelStreamEvent.Chunk(_)) ++ Stream.emit(ModelStreamEvent.Completed(c.usage))
        }

  /** A toy "provider": asks for the clock tool once, then answers with its result. */
  val ruleBased: ChatModel[IO] = fromCompletions { call =>
    val toolResult = call.request.messages.collectFirst {
      case Message.ToolResult(_, _, ToolResultContent.Output(value)) => value.noSpaces
    }
    toolResult match
      case None =>
        IO.pure(Completion("", Vector(ToolCall(CallId("t1"), ToolName("clock"), Json.obj())), None))
      case Some(time) =>
        IO.pure(
          Completion(s"The time is $time.", Vector.empty, Some(Usage(inputTokens = 42, outputTokens = 7)))
        )
  }
  // end:custom-model

  val clock: Tool[IO, Json, String] =
    Tool.readOnly[IO, Json, String]("clock", "The current time", Json.obj())(_ => IO.pure("12:00"))

  def run: IO[Unit] = SigRuntime.resource[IO]().use { runtime =>
    for
      agent <- IO.fromEither(Agent.of[IO](ruleBased, Vector(clock)))
      result <- runtime.runToEnd(agent, Vector(Message.User("What time is it?")))
      _ <- IO.println(s"Outcome: ${result.outcome}")
      _ <- IO
        .raiseError(IllegalStateException(s"unexpected ${result.outcome}"))
        .whenA(result.outcome != Outcome.Succeeded("The time is \"12:00\"."))
    yield ()
  }
