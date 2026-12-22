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

import cats.effect.{IO, IOApp, Ref}
import cats.syntax.all.*
import io.circe.{Codec, Json}
import io.circe.syntax.*
import sig.machine.*
import sig.model.*
import sig.runtime.*
import sig.testkit.{Reply, ScriptedModel}

import scala.concurrent.duration.*

/**
 * Typed tools, validation, policies and an approver. Run with
 * `sbt "examples/runMain sig.examples.TypedTools"`.
 */
object TypedTools extends IOApp.Simple:

  // snippet:typed-tools
  final case class OrderId(orderId: String) derives Codec.AsObject
  final case class Order(orderId: String, status: String, cents: Int) derives Codec.AsObject
  final case class Refund(orderId: String, cents: Int) derives Codec.AsObject
  final case class Receipt(refundId: String) derives Codec.AsObject

  // Read-only: runs as soon as the model asks. A raised ToolError is reported to the model as a failure.
  val lookupOrder: Tool[IO, OrderId, Order] =
    Tool.readOnly[IO, OrderId, Order]("lookup_order", "Look up an order by id", Schemas.orderId)(o =>
      if o.orderId == "A-17" then IO.pure(Order("A-17", "delivered damaged", 1999))
      else IO.raiseError(ToolError(s"no order ${o.orderId}"))
    )

  // Side-effecting: requires approval by default, and is never retried when its outcome is unknown.
  def refund(made: Ref[IO, Vector[Refund]]): Tool[IO, Refund, Receipt] =
    Tool
      .sideEffecting[IO, Refund, Receipt]("refund", "Refund part or all of an order", Schemas.refund)(r =>
        made.update(_ :+ r).as(Receipt(s"R-${r.orderId}"))
      )
      .validated(r => Either.cond(r.cents > 0, (), "cents must be positive")) // checked before the body runs
      .withTimeout(10.seconds)

  // Approves refunds up to $50. It sees the exact call, and only that call may run.
  val approver: Approver[IO] = Approver(request =>
    IO.pure(
      request.call.arguments.as[Refund] match
        case Right(r) if r.cents <= 5000 => ApprovalDecision.Approved
        case _ => ApprovalDecision.Denied("refunds over $50 need a person")
    )
  )
  // end:typed-tools

  /** Hand-written JSON Schemas: Sig does not derive them yet (ADR-0011). */
  object Schemas:
    private def obj(fields: (String, String)*): Json = Json.obj(
      "type" -> "object".asJson,
      "properties" -> Json.obj(fields.map((n, t) => n -> Json.obj("type" -> t.asJson))*),
      "required" -> fields.map(_._1).asJson
    )
    val orderId: Json = obj("orderId" -> "string")
    val refund: Json = obj("orderId" -> "string", "cents" -> "integer")

  def run: IO[Unit] = SigRuntime.resource[IO]().use { runtime =>
    def call(id: String, tool: String, args: Json) = ToolCall(CallId(id), ToolName(tool), args)
    for
      made <- Ref[IO].of(Vector.empty[Refund])
      model <- ScriptedModel[IO](
        Reply.toolCalls("", call("c1", "lookup_order", OrderId("A-17").asJson)),
        Reply.toolCalls("", call("c2", "refund", Refund("A-17", 1999).asJson)),
        Reply.text("Refunded $19.99 (receipt R-A-17).")
      )
      agent <- IO.fromEither(Agent.of[IO](model, Vector(lookupOrder, refund(made)), Some(approver)))
      result <- runtime.runToEnd(agent, Vector(Message.User("Order A-17 arrived broken.")))
      refunds <- made.get
      _ <- IO.println(s"Outcome: ${result.outcome}\nRefunds: $refunds")
      _ <- IO.raiseError(IllegalStateException("expected one refund")).whenA(refunds.size != 1)
    yield ()
  }
