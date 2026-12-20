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

import cats.effect.IO
import cats.syntax.all.*
import cats.effect.testkit.TestControl
import io.circe.Json
import munit.CatsEffectSuite
import sig.machine.*
import sig.machine.Observation.*
import sig.model.*
import sig.runtime.*

import scala.concurrent.duration.*

class ScriptedModelSuite extends CatsEffectSuite:

  private def call(n: Long): Command.CallModel =
    Command.CallModel(CommandId(n), ModelRequest(None, Vector(Message.User("hi")), Vector.empty), 1, None)

  private def observe(model: ScriptedModel[IO], n: Long): IO[List[Observation]] =
    ModelObservations.of(model, call(n)).compile.toList

  test("replies are played in order, one per call, and every call is recorded"):
    for
      model <- ScriptedModel[IO](Reply.text("first"), Reply.text("second"))
      a <- observe(model, 1)
      b <- observe(model, 2)
      calls <- model.calls
      _ <- model.assertExhausted
    yield
      assertEquals(a.head, ModelChunkReceived(CommandId(1), ModelChunk.Text("first")))
      assertEquals(b.head, ModelChunkReceived(CommandId(2), ModelChunk.Text("second")))
      assertEquals(calls.size, 2)

  test("text is streamed in word chunks that concatenate to exactly the text"):
    val text = "It ships  today, \nprobably."
    for
      model <- ScriptedModel[IO](Reply.text(text).withUsage(10, 4))
      obs <- observe(model, 1)
    yield
      val chunks = obs.collect { case ModelChunkReceived(_, ModelChunk.Text(t)) => t }
      assert(chunks.size > 1)
      assertEquals(chunks.mkString, text)
      assertEquals(obs.last, ModelCompleted(CommandId(1), Some(Usage(10, 4))))

  test("tool calls follow the text"):
    val refund = ToolCall(CallId("c1"), ToolName("refund"), Json.obj())
    for
      model <- ScriptedModel[IO](Reply.toolCalls("Refunding.", refund))
      obs <- observe(model, 1)
    yield assertEquals(
      obs,
      List(
        ModelChunkReceived(CommandId(1), ModelChunk.Text("Refunding.")),
        ModelChunkReceived(CommandId(1), ModelChunk.ToolCallChunk(refund)),
        ModelCompleted(CommandId(1), None)
      )
    )

  test("a call beyond the script fails visibly as a non-retryable model failure"):
    for
      model <- ScriptedModel[IO](Reply.text("only"))
      _ <- observe(model, 1)
      extra <- observe(model, 2)
      exhausted <- model.assertExhausted.attempt
    yield
      extra match
        case List(ModelFailed(_, ModelError(message, false))) =>
          assert(message.contains("call 2 has no reply"))
        case other => fail(s"unexpected $other")
      assert(exhausted.isLeft, "assertExhausted must fail after a call beyond the script")

  test("assertExhausted fails while replies remain"):
    for
      model <- ScriptedModel[IO](Reply.text("a"), Reply.text("b"))
      _ <- observe(model, 1)
      result <- model.assertExhausted.attempt
    yield assert(result.left.exists(_.getMessage.contains("1 of 2 replies unused")))

  test("a call that fails the reply's expectation makes the stream fail"):
    for
      model <- ScriptedModel[IO](Reply.text("a").expecting("an output cap")(_.maxOutputTokens.isDefined))
      obs <- observe(model, 1)
    yield obs match
      case List(ModelFailed(_, ModelError(message, false))) => assert(message.contains("an output cap"))
      case other => fail(s"unexpected $other")

  test("scripted failures: known, mid-stream, unexpected and truncated"):
    val overloaded = ModelError("overloaded", retryable = true)
    for
      model <- ScriptedModel[IO](
        Reply.failure("overloaded", retryable = true),
        Reply.text("partial answer").thenFail(overloaded),
        Reply.crash(IllegalStateException("bug")),
        Reply.text("cut").truncated
      )
      a <- observe(model, 1)
      b <- observe(model, 2)
      c <- observe(model, 3)
      d <- observe(model, 4)
    yield
      assertEquals(a, List(ModelFailed(CommandId(1), overloaded)))
      assertEquals(b.last, ModelFailed(CommandId(2), overloaded))
      assertEquals(b.size, 3)
      assert(c.last.asInstanceOf[ModelFailed].error.message.contains("IllegalStateException"))
      assertEquals(d.last, ModelFailed(CommandId(4), ModelObservations.truncated))

  test("chunk delays are deterministic under TestControl"):
    val program = for
      model <- ScriptedModel[IO](Reply.text("one two three").withChunkDelay(1.second))
      start <- IO.monotonic
      obs <- observe(model, 1)
      end <- IO.monotonic
    yield (obs.size, end - start)
    TestControl.executeEmbed(program).assertEquals((4, 3.seconds))

  test("a cancelled call releases its stream"):
    for
      model <- ScriptedModel[IO](Reply.text("a b c d").withChunkDelay(1.hour))
      fiber <- observe(model, 1).start
      _ <- IO.sleep(20.millis)
      openDuring <- model.openStreams
      _ <- fiber.cancel
      openAfter <- model.openStreams
    yield assertEquals((openDuring, openAfter), (1, 0))

  test("the same script produces the same observations every time"):
    val script = Vector(Reply.text("Checking the order."), Reply.toolCall("c1", "lookup", Json.obj()))
    def once = ScriptedModel[IO](script*).flatMap(m => (observe(m, 1), observe(m, 2)).tupled)
    (once, once).tupled.map((a, b) => assertEquals(a, b))
