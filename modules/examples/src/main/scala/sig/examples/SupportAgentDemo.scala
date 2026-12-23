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
 * The M0 demo: a support agent with a read tool, a write tool that needs approval, a budget and a
 * cancellation, all offline. Run with `sbt "examples/runMain sig.examples.SupportAgentDemo"`.
 *
 *   1. A small refund is approved and made; a large one is denied and the model is told so.
 *   2. A run is cancelled while a slow carrier lookup is running; the lookup is stopped and finalized.
 *   3. Both runs replay exactly from their journals.
 */
object SupportAgentDemo extends IOApp.Simple:

  final case class OrderId(orderId: String) derives Codec.AsObject
  final case class Order(orderId: String, status: String, cents: Int) derives Codec.AsObject
  final case class Refund(orderId: String, cents: Int) derives Codec.AsObject, CanEqual
  final case class Receipt(refundId: String) derives Codec.AsObject

  private val orders = Map(
    "A-17" -> Order("A-17", "delivered damaged", 1999),
    "B-42" -> Order("B-42", "delivered", 12900)
  )

  private def schema(fields: (String, String)*): Json = Json.obj(
    "type" -> "object".asJson,
    "properties" -> Json.obj(fields.map((n, t) => n -> Json.obj("type" -> t.asJson))*),
    "required" -> fields.map(_._1).asJson
  )

  private val lookupOrder =
    Tool.readOnly[IO, OrderId, Order]("lookup_order", "Look up an order", schema("orderId" -> "string"))(o =>
      IO.fromOption(orders.get(o.orderId))(ToolError(s"no order ${o.orderId}"))
    )

  private def refund(made: Ref[IO, Vector[Refund]]) =
    Tool
      .sideEffecting[IO, Refund, Receipt](
        "refund",
        "Refund an order",
        schema("orderId" -> "string", "cents" -> "integer")
      )(r => made.update(_ :+ r).as(Receipt(s"R-${r.orderId}")))
      .validated(r => Either.cond(r.cents > 0, (), "cents must be positive"))

  /** A slow call to a carrier's API: cooperative, so a cancel stops it and its connection is released. */
  private def carrierStatus(log: Ref[IO, Vector[String]]) =
    Tool.readOnly[IO, OrderId, String](
      "carrier_status",
      "Ask the carrier where a parcel is",
      schema("orderId" -> "string")
    )(o =>
      cats.effect.Resource
        .make(log.update(_ :+ s"opened carrier connection for ${o.orderId}"))(_ =>
          log.update(_ :+ s"closed carrier connection for ${o.orderId}")
        )
        .use(_ => IO.sleep(30.seconds).as("in transit"))
    )

  /** The business rule: refunds up to $50 are approved automatically; larger ones need a person. */
  private val approver: Approver[IO] = Approver(request =>
    IO.pure(request.call.arguments.as[Refund] match
      case Right(r) if r.cents <= 5000 => ApprovalDecision.Approved
      case _ => ApprovalDecision.Denied("refunds over $50 need a person"))
  )

  private val budget = Budget.default.copy(maxModelCalls = 6, maxToolCalls = 6, deadline = 1.minute)

  private def call(id: String, tool: String, args: Json) = ToolCall(CallId(id), ToolName(tool), args)

  private def show(e: RunEvent): Option[String] = e match
    case RunEvent.ToolExecutionStarted(_, c) =>
      Some(s"tool started    ${c.name.value} ${c.arguments.noSpaces}")
    case RunEvent.ToolFinished(_, c, ToolOutcome.Succeeded(json)) =>
      Some(s"tool finished   ${c.name.value}: ${json.noSpaces}")
    case RunEvent.ToolFinished(_, c, o) => Some(s"tool finished   ${c.name.value}: $o")
    case RunEvent.ApprovalGranted(_, c) => Some(s"approved        ${c.name.value} ${c.arguments.noSpaces}")
    case RunEvent.ToolDenied(c, reason) =>
      Some(s"denied          ${c.name.value} ${c.arguments.noSpaces}: $reason")
    case RunEvent.RunFinished(outcome) => Some(s"run finished    $outcome")
    case _ => None

  private def runAndShow(runtime: SigRuntime[IO], agent: Agent[IO], question: String)(
      during: RunHandle[IO] => IO[Unit]
  ): IO[RunResult] =
    IO.println(s"\nCustomer: $question") *>
      runtime.start(agent, Vector(Message.User(question))).use { run =>
        during(run).start *>
          run.events.evalMap(e => show(e).traverse_(line => IO.println(s"  $line"))).compile.drain *>
          run.settled
      }

  private def checkReplay(agent: Agent[IO], result: RunResult): IO[Unit] =
    Replay.run(agent.spec, result.journal) match
      case Right(trace) if trace == result.trace =>
        IO.println(s"  replay: ${result.journal.size} journal entries reproduce the run exactly")
      case other => IO.raiseError(IllegalStateException(s"replay failed: $other"))

  def run: IO[Unit] = SigRuntime.resource[IO]().use { runtime =>
    for
      made <- Ref[IO].of(Vector.empty[Refund])
      log <- Ref[IO].of(Vector.empty[String])
      // 1. Two refunds in one reply: the small one is approved, the large one denied.
      model1 <- ScriptedModel[IO](
        Reply.toolCalls(
          "Let me check both orders. ",
          call("c1", "lookup_order", OrderId("A-17").asJson),
          call("c2", "lookup_order", OrderId("B-42").asJson)
        ),
        Reply.toolCalls(
          "",
          call("c3", "refund", Refund("A-17", 1999).asJson),
          call("c4", "refund", Refund("B-42", 12900).asJson)
        ),
        Reply.text(
          "I refunded $19.99 for A-17. The $129 refund for B-42 needs a colleague; I have passed it on."
        )
      )
      agent1 <- IO.fromEither(
        Agent.of[IO](model1, Vector(lookupOrder, refund(made)), Some(approver), budget = budget)
      )
      first <- runAndShow(
        runtime,
        agent1,
        "A-17 arrived broken and B-42 is the wrong size. Refund both, please."
      )(_ => IO.unit)
      _ <- IO.println(s"  outcome: ${first.outcome}")
      _ <- checkReplay(agent1, first)
      // 2. The customer gives up while the carrier is being asked: the run is cancelled.
      model2 <- ScriptedModel[IO](
        Reply.toolCalls("Asking the carrier. ", call("c1", "carrier_status", OrderId("A-17").asJson))
      )
      agent2 <- IO.fromEither(Agent.of[IO](model2, Vector(carrierStatus(log)), budget = budget))
      second <- runAndShow(runtime, agent2, "Where is my parcel?")(run => IO.sleep(300.millis) *> run.cancel)
      _ <- IO.println(s"  outcome: ${second.outcome}")
      _ <- checkReplay(agent2, second)
      refunds <- made.get
      connections <- log.get
      _ <- IO.println(
        s"\nRefunds actually made: ${refunds.map(r => s"${r.orderId} ${r.cents}c").mkString(", ")}"
      )
      _ <- IO.println(s"Carrier tool resources: ${connections.mkString("; ")}")
      _ <- IO
        .raiseError(IllegalStateException("expected exactly the small refund"))
        .whenA(refunds != Vector(Refund("A-17", 1999)))
      _ <- IO
        .raiseError(IllegalStateException("carrier connection not closed"))
        .whenA(!connections.exists(_.startsWith("closed")))
      _ <- IO
        .raiseError(IllegalStateException(s"unexpected ${second.outcome}"))
        .whenA(second.outcome != Outcome.Cancelled(CancelSource.Caller))
    yield ()
  }
