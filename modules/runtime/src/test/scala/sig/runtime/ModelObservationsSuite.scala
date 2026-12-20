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

import cats.effect.{IO, Ref}
import fs2.Stream
import munit.CatsEffectSuite
import sig.machine.*
import sig.machine.Observation.*
import sig.model.*

import scala.concurrent.duration.*

class ModelObservationsSuite extends CatsEffectSuite:

  private val request = ModelRequest(None, Vector(Message.User("hi")), Vector.empty)
  private val command: Command.CallModel =
    Command.CallModel(CommandId(7), request, attempt = 1, maxOutputTokens = Some(100))
  private val id = command.id

  private def model(events: Stream[IO, ModelStreamEvent]): ChatModel[IO] = _ => events

  private def observe(events: Stream[IO, ModelStreamEvent]): IO[List[Observation]] =
    ModelObservations.of(model(events), command).compile.toList

  private def text(s: String) = ModelStreamEvent.Chunk(ModelChunk.Text(s))

  test("each chunk becomes an observation in order, then exactly one completion"):
    observe(Stream(text("a"), text("b"), ModelStreamEvent.Completed(Some(Usage(3, 2))))).assertEquals(
      List(
        ModelChunkReceived(id, ModelChunk.Text("a")),
        ModelChunkReceived(id, ModelChunk.Text("b")),
        ModelCompleted(id, Some(Usage(3, 2)))
      )
    )

  test("anything a provider emits after completing is ignored"):
    observe(Stream(ModelStreamEvent.Completed(None), text("late"), ModelStreamEvent.Completed(None)))
      .assertEquals(List(ModelCompleted(id, None)))

  test("a known provider failure after some chunks keeps the chunks and ends with ModelFailed"):
    val error = ModelError("overloaded", retryable = true)
    observe(Stream(text("a")) ++ Stream.raiseError[IO](ModelCallException(error)))
      .assertEquals(List(ModelChunkReceived(id, ModelChunk.Text("a")), ModelFailed(id, error)))

  test("an unexpected exception is a non-retryable failure"):
    observe(Stream.raiseError[IO](IllegalStateException("bug"))).map {
      case List(ModelFailed(`id`, ModelError(message, false))) =>
        assert(message.contains("IllegalStateException"))
      case other => fail(s"unexpected $other")
    }

  test("a stream that ends without completing is a retryable truncation failure"):
    observe(Stream(text("a"))).assertEquals(
      List(ModelChunkReceived(id, ModelChunk.Text("a")), ModelFailed(id, ModelObservations.truncated))
    )

  test("the request and the output cap reach the provider unchanged"):
    for
      seen <- Ref[IO].of(Option.empty[ModelCall])
      capturing: ChatModel[IO] = call =>
        Stream.eval(seen.set(Some(call))).as(ModelStreamEvent.Completed(None))
      _ <- ModelObservations.of(capturing, command).compile.drain
      call <- seen.get
    yield assertEquals(call, Some(ModelCall(request, Some(100))))

  test("stopping the observation stream releases the provider's stream resources"):
    for
      released <- Ref[IO].of(false)
      provider = Stream.bracket(IO.unit)(_ => released.set(true)) >> (Stream(text("a")) ++ Stream.never[IO])
      first <- ModelObservations.of(model(provider), command).take(1).compile.toList
      wasReleased <- released.get
    yield
      assertEquals(first, List(ModelChunkReceived(id, ModelChunk.Text("a"))))
      assert(wasReleased)

  test("cancelling the consuming fiber releases the provider's stream resources"):
    for
      released <- Ref[IO].of(false)
      provider = Stream.bracket(IO.unit)(_ => released.set(true)) >> Stream.never[IO]
      fiber <- ModelObservations.of(model(provider), command).compile.drain.start
      _ <- IO.sleep(10.millis)
      _ <- fiber.cancel
      wasReleased <- released.get
    yield assert(wasReleased)
