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
import sig.testkit.*

import scala.concurrent.duration.*

/**
 * The sequential interpreter end to end, offline: a scripted model, two in-memory tools and an approval rule.
 *
 * Run with `sbt "examples/runMain sig.examples.LiveRunDemo"`.
 */
object LiveRunDemo extends IOApp.Simple:

  final case class OrderId(orderId: String) derives Codec.AsObject
  final case class Order(orderId: String, status: String, cents: Int) derives Codec.AsObject
  final case class Refund(orderId: String, cents: Int) derives Codec.AsObject
  final case class Receipt(refundId: String) derives Codec.AsObject

  private val schema = Json.obj("type" -> "object".asJson)
  private val orders = Map("A-17" -> Order("A-17", "delivered damaged", 1999))

  private def tools(refunds: Ref[IO, Vector[Refund]]): Vector[Tool[IO, ?, ?]] = Vector(
    Tool.readOnly[IO, OrderId, Order]("lookup_order", "Look up an order by id", schema)(o =>
      IO.fromOption(orders.get(o.orderId))(ToolError(s"no order ${o.orderId}"))
    ),
    Tool
      .sideEffecting[IO, Refund, Receipt]("refund", "Refund an order", schema)(r =>
        refunds.update(_ :+ r).as(Receipt(s"R-${r.orderId}"))
      )
      .validated(r => Either.cond(r.cents > 0, (), "cents must be positive"))
  )

  /** Approves refunds up to $50; anything larger needs a person, so it is denied here. */
  private val approver: Approver[IO] = Approver(request =>
    val cents = request.call.arguments.hcursor.get[Int]("cents").getOrElse(Int.MaxValue)
    val decision =
      if cents <= 5000 then ApprovalDecision.Approved
      else ApprovalDecision.Denied("refunds over $50 need a person")
    IO.println(s"     approver  ${request.call.name.value} ${request.call.arguments.noSpaces} -> $decision")
      .as(decision)
  )

  private def call(id: String, tool: String, args: (String, Json)*) =
    ToolCall(CallId(id), ToolName(tool), Json.obj(args*))

  def run: IO[Unit] = SigRuntime.resource[IO]().use { runtime =>
    for
      refunds <- Ref[IO].of(Vector.empty[Refund])
      model <- ScriptedModel[IO](
        Reply
          .toolCalls("Let me look at that order. ", call("c1", "lookup_order", "orderId" -> "A-17".asJson))
          .withUsage(420, 18)
          .withChunkDelay(20.millis),
        Reply
          .toolCalls("", call("c2", "refund", "orderId" -> "A-17".asJson, "cents" -> 1999.asJson))
          .withUsage(510, 22),
        Reply
          .text("I have refunded $19.99 for order A-17 (receipt R-A-17).")
          .withUsage(560, 17)
          .withChunkDelay(20.millis)
      )
      agent <- IO.fromEither(
        Agent
          .of[IO](model, tools(refunds), Some(approver), Some("You are a support agent for ACME."))
          .leftMap(IllegalArgumentException(_))
      )
      _ <- IO.println("Live run: events as the consumer receives them\n")
      result <- runtime
        .start(agent, Vector(Message.User("Order A-17 arrived broken. Please refund it.")))
        .use { h =>
          h.events.evalMap(e => IO.println(s"  event  ${show(e)}")).compile.drain *> h.result
        }
      done <- refunds.get
      _ <- IO.println(s"\nOutcome:       ${result.outcome}")
      _ <- IO.println(s"Refunds made:  $done")
      _ <- IO.println(
        s"Model calls:   ${result.state.modelCalls}, tool executions: ${result.state.toolCalls}"
      )
      _ <- IO.println(
        s"Tokens:        ${result.state.tokensCounted} (${result.state.ledger.size} ledger entries)"
      )
      _ <- IO.println(s"Journal:       ${result.journal.size} observations")
      replay = Machine.run(agent.spec, result.observations)
      _ <- IO.println(
        s"Replaying the journal through the pure machine reproduces the trace: ${replay == result.trace}"
      )
      _ <- IO.raiseError(IllegalStateException("replay diverged")).whenA(replay != result.trace)
    yield ()
  }

  private def show(value: Any): String =
    val text = value.toString.replaceAll("\\s+", " ")
    if text.length <= 140 then text else text.take(137) + "..."
