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

import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import io.circe.{Codec, Json}
import io.circe.syntax.*
import munit.CatsEffectSuite
import sig.model.*

import scala.concurrent.duration.*

class ToolSuite extends CatsEffectSuite:

  final case class Refund(orderId: String, cents: Int) derives Codec.AsObject
  final case class Receipt(refundId: String) derives Codec.AsObject

  private val schema = Json.obj("type" -> "object".asJson)

  /** A refund tool that counts how often its body runs. */
  private def refundTool(runs: Ref[IO, Int]) =
    Tool
      .sideEffecting[IO, Refund, Receipt]("refund", "Refund an order", schema)(r =>
        runs.update(_ + 1).as(Receipt(s"R-${r.orderId}"))
      )
      .validated(r => Either.cond(r.cents > 0, (), "cents must be positive"))

  private val good = Json.obj("orderId" -> "A-17".asJson, "cents" -> 1999.asJson)

  test("Agent.of rejects a tool timeout that is not positive"):
    val model: ChatModel[IO] = _ => fs2.Stream.empty
    val tool = Tool.readOnly[IO, Json, Json]("t", "d", Json.obj())(IO.pure)
    assertEquals(
      Agent.of[IO](model, Vector(tool.withTimeout(Duration.Zero))).left.map(_.problems),
      Left(Vector(AgentProblem.NonPositiveTimeout(Vector(ToolName("t")))))
    )
    assert(Agent.of[IO](model, Vector(tool.withTimeout(1.second))).isRight)

  test("valid arguments are decoded, the body runs once, and the result is encoded"):
    for
      runs <- Ref[IO].of(0)
      outcome <- refundTool(runs).execute(good)
      n <- runs.get
    yield
      assertEquals(outcome, ToolOutcome.Succeeded(Json.obj("refundId" -> "R-A-17".asJson)))
      assertEquals(n, 1)

  test("malformed arguments never reach the body; the model gets an error naming the tool"):
    val malformed = Vector(
      Json.obj("orderId" -> "A-17".asJson),
      Json.obj("orderId" -> 17.asJson, "cents" -> 1999.asJson),
      Json.fromString("refund A-17"),
      Json.Null
    )
    for
      runs <- Ref[IO].of(0)
      outcomes <- malformed.traverse(refundTool(runs).execute)
      n <- runs.get
    yield
      assertEquals(n, 0)
      outcomes.foreach {
        case ToolOutcome.Failed(message) =>
          assert(message.startsWith("invalid arguments for tool 'refund'"), message)
        case other => fail(s"expected a failure, got $other")
      }

  test("arguments that decode but fail semantic validation never reach the body"):
    for
      runs <- Ref[IO].of(0)
      tool = refundTool(runs)
      prepared = tool.prepare(Json.obj("orderId" -> "A-17".asJson, "cents" -> (-5).asJson))
      n <- runs.get
    yield
      assertEquals(
        prepared.left.toOption,
        Some("invalid arguments for tool 'refund': cents must be positive")
      )
      assertEquals(n, 0)

  test("prepare runs nothing: the body starts only when the returned action is run"):
    for
      runs <- Ref[IO].of(0)
      prepared = refundTool(runs).prepare(good)
      before <- runs.get
      outcome <- prepared.toOption.get
      after <- runs.get
    yield
      assertEquals((before, after), (0, 1))
      assert(outcome.isInstanceOf[ToolOutcome.Succeeded])

  test("a ToolError is a known failure, even for a side-effecting tool"):
    val tool = Tool.sideEffecting[IO, Refund, Receipt]("refund", "d", schema)(_ =>
      IO.raiseError(ToolError("order A-17 is not refundable"))
    )
    tool.execute(good).assertEquals(ToolOutcome.Failed("order A-17 is not refundable"))

  test("an unexpected error is Unknown for a side-effecting tool, but a known failure for a read-only one"):
    val boom = IllegalStateException("connection reset")
    val write = Tool.sideEffecting[IO, Refund, Receipt]("refund", "d", schema)(_ => IO.raiseError(boom))
    val read = Tool.readOnly[IO, Refund, Receipt]("lookup", "d", schema)(_ => IO.raiseError(boom))
    for
      w <- write.execute(good)
      r <- read.execute(good)
    yield
      assertEquals(w, ToolOutcome.Unknown(UnknownReason.FailedDuringExecution))
      assertEquals(r, ToolOutcome.Failed("tool 'lookup' failed: IllegalStateException: connection reset"))

  test("a body that throws while building its effect is handled like a raised error"):
    val tool =
      Tool.readOnly[IO, Refund, Receipt]("lookup", "d", schema)(_ => throw IllegalStateException("eager"))
    tool.execute(good).map(o => assert(o.isInstanceOf[ToolOutcome.Failed]))

  test("constructors give safe defaults; builders change them"):
    val read = Tool.readOnly[IO, Refund, Receipt]("lookup", "d", schema)(_ => IO.never)
    val write = Tool.sideEffecting[IO, Refund, Receipt]("refund", "d", schema)(_ => IO.never)
    assertEquals(
      (read.spec.policy, read.spec.onUnknown, read.spec.effect),
      (ToolPolicy.Auto, UnknownOutcomePolicy.ReportToModel, ToolEffect.ReadOnly)
    )
    assertEquals(
      (write.spec.policy, write.spec.onUnknown, write.spec.effect),
      (ToolPolicy.RequireApproval, UnknownOutcomePolicy.Halt, ToolEffect.SideEffecting)
    )
    assertEquals(write.withPolicy(ToolPolicy.Deny).spec.policy, ToolPolicy.Deny)
    assertEquals(
      read.withCancellation(CancellationMode.Uninterruptible).spec.cancellation,
      CancellationMode.Uninterruptible
    )

  test("a per-call resource is released when the call is cancelled"):
    for
      acquired <- Ref[IO].of(0)
      released <- Ref[IO].of(0)
      connection = Resource.make(acquired.update(_ + 1))(_ => released.update(_ + 1))
      tool = Tool.readOnly[IO, Refund, Receipt]("lookup", "d", schema)(_ => connection.use(_ => IO.never))
      fiber <- tool.execute(good).start
      _ <- IO.sleep(10.millis)
      _ <- fiber.cancel
      counts <- (acquired.get, released.get).tupled
      outcome <- fiber.join
    yield
      assertEquals(counts, (1, 1))
      assert(outcome.isCanceled)
