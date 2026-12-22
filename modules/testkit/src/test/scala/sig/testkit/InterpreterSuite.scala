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

import cats.effect.{Deferred, IO, Ref, Resource}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import fs2.Stream
import io.circe.{Codec, Json}
import io.circe.parser.decode
import io.circe.syntax.*
import munit.CatsEffectSuite
import sig.machine.*
import sig.model.*
import sig.runtime.*

import scala.concurrent.duration.*

/** End-to-end runs of the sequential interpreter with the scripted model and in-memory tools. */
class InterpreterSuite extends CatsEffectSuite:

  final case class OrderId(orderId: String) derives Codec.AsObject
  final case class Order(orderId: String, status: String) derives Codec.AsObject
  final case class Refund(orderId: String, cents: Int) derives Codec.AsObject
  final case class Receipt(refundId: String) derives Codec.AsObject

  private val schema = Json.obj("type" -> "object".asJson)
  private val hello = Vector(Message.User("Order A-17 arrived broken. Please refund it."))

  /** Harmless in-memory tools: an order lookup and a refund that only records itself. */
  private final class Shop(val refunds: Ref[IO, Vector[Refund]], val lookups: Ref[IO, Int]):
    val lookup: Tool[IO, OrderId, Order] =
      Tool.readOnly[IO, OrderId, Order]("lookup_order", "Look up an order", schema)(o =>
        lookups.update(_ + 1).as(Order(o.orderId, "delivered"))
      )
    val refund: Tool[IO, Refund, Receipt] =
      Tool
        .sideEffecting[IO, Refund, Receipt]("refund", "Refund an order", schema)(r =>
          refunds.update(_ :+ r).as(Receipt(s"R-${r.orderId}"))
        )
        .validated(r => Either.cond(r.cents > 0, (), "cents must be positive"))

  private def shop: IO[Shop] = (Ref[IO].of(Vector.empty[Refund]), Ref[IO].of(0)).mapN(Shop(_, _))

  private def agent(
      model: ChatModel[IO],
      tools: Vector[Tool[IO, ?, ?]],
      approver: Option[Approver[IO]] = None,
      budget: Budget = Budget.default
  ): Agent[IO] =
    Agent
      .of[IO](model, tools, approver, Some("You are a support agent."), budget)
      .fold(e => throw e, identity)

  private val runtime = ResourceFunFixture(SigRuntime.resource[IO]())

  private def call(id: String, tool: String, args: (String, Json)*) =
    ToolCall(CallId(id), ToolName(tool), Json.obj(args*))
  private val lookupA17 = call("c1", "lookup_order", "orderId" -> "A-17".asJson)
  private val refundA17 = call("c2", "refund", "orderId" -> "A-17".asJson, "cents" -> 1999.asJson)

  private def kinds(events: Vector[RunEvent]): Vector[String] =
    events.filterNot(_.isInstanceOf[RunEvent.TextDelta]).map(_.toString.takeWhile(_ != '('))

  /** Consumes events until one satisfies `p`, so a test can act at a precise point of the run. */
  private def awaitEvent(handle: RunHandle[IO])(p: RunEvent => Boolean): IO[Unit] =
    handle.events.find(p).compile.lastOrError.void

  // ---- a complete run ----

  runtime.test("a three-step run: lookup, approved refund, final answer"): rt =>
    for
      s <- shop
      model <- ScriptedModel[IO](
        Reply.toolCalls("Let me check the order. ", lookupA17).withUsage(100, 20),
        Reply.toolCalls("", refundA17).withUsage(150, 10),
        Reply.text("Refunded: R-A-17.").withUsage(200, 5)
      )
      approver <- ScriptedApprover[IO](ApprovalDecision.Approved)
      delivered <- Ref[IO].of(Vector.empty[RunEvent])
      result <- rt
        .start(agent(model, Vector(s.lookup, s.refund), Some(approver)), hello)
        .use(h => h.events.evalTap(e => delivered.update(_ :+ e)).compile.drain *> h.result)
      refunds <- s.refunds.get
      got <- delivered.get
      requests <- approver.requests
      _ <- model.assertExhausted
      open <- model.openStreams
    yield
      assertEquals(result.outcome, Outcome.Succeeded("Refunded: R-A-17."))
      assertEquals(refunds, Vector(Refund("A-17", 1999)))
      assertEquals(requests.map(_.call), Vector(refundA17))
      assertEquals(
        kinds(result.events),
        Vector(
          "RunStarted",
          "ModelCallRequested",
          "ToolCallReceived",
          "ModelCallCompleted",
          "ToolExecutionRequested",
          "ToolExecutionStarted",
          "ToolFinished",
          "ModelCallRequested",
          "ToolCallReceived",
          "ModelCallCompleted",
          "ApprovalRequested",
          "ApprovalGranted",
          "ToolExecutionRequested",
          "ToolExecutionStarted",
          "ToolFinished",
          "ModelCallRequested",
          "ModelCallCompleted",
          "RunFinished"
        )
      )
      // A consumer that keeps up receives every event, in the machine's order.
      assertEquals(got, result.events)
      assertEquals(
        result.state.ledger.map(_.report),
        Vector(100L -> 20L, 150L -> 10L, 200L -> 5L).map((i, o) => UsageReport.Observed(Usage(i, o)))
      )
      assertEquals(open, 0)

  runtime.test(
    "the live trace equals the pure machine over the recorded journal, also after a JSON round trip"
  ): rt =>
    for
      s <- shop
      model <- ScriptedModel[IO](
        Reply.toolCalls("Checking. ", lookupA17),
        Reply.toolCalls("", refundA17),
        Reply.text("Done.")
      )
      a = agent(model, Vector(s.lookup, s.refund), Some(Approver.allowAll[IO]))
      result <- rt.runToEnd(a, hello)
    yield
      assertEquals(result.journal.map(_.sequence), (1L to result.journal.size.toLong).toVector)
      assertEquals(Machine.run(a.spec, result.observations), result.trace)
      val json = result.journal.asJson.noSpaces
      val replayed = decode[Vector[JournalEntry]](json).map(j => Machine.run(a.spec, j.map(_.observation)))
      assertEquals(replayed, Right(result.trace))

  // ---- validation, approval and denial ----

  runtime.test("a refund needing approval is denied and never executed (ARCHITECTURE.md section 11.1)"): rt =>
    for
      s <- shop
      model <- ScriptedModel[IO](
        Reply.toolCalls("", refundA17),
        Reply.text("I could not issue the refund without approval.")
      )
      result <- rt.runToEnd(agent(model, Vector(s.refund), Some(Approver.denyAll[IO])), hello)
      refunds <- s.refunds.get
      calls <- model.calls
      _ <- model.assertExhausted
    yield
      assert(result.events.exists {
        case RunEvent.ToolDenied(c, _) => c.name == ToolName("refund")
        case _ => false
      })
      assertEquals(refunds, Vector.empty)
      assertEquals(result.outcome, Outcome.Succeeded("I could not issue the refund without approval."))
      assert(!result.observations.exists(_.isInstanceOf[Observation.ToolStarted]))
      // The model saw the denial as a structured result.
      assert(calls(1).request.messages.exists {
        case Message.ToolResult(_, _, _: ToolResultContent.Denied) => true
        case _ => false
      })

  runtime.test("an approver that fails is recorded as unavailable, not as a denial; nothing runs"): rt =>
    for
      s <- shop
      model <- ScriptedModel[IO](Reply.toolCalls("", refundA17), Reply.text("Sorry."))
      failing = Approver[IO](_ => IO.raiseError(RuntimeException("approval service down")))
      result <- rt.runToEnd(agent(model, Vector(s.refund), Some(failing)), hello)
      refunds <- s.refunds.get
    yield
      assertEquals(refunds, Vector.empty)
      assert(
        result.events.contains(
          RunEvent.ApprovalUnavailable(CommandId(2), refundA17, "the approver failed: approval service down")
        )
      )
      assert(!result.events.exists(_.isInstanceOf[RunEvent.ToolDenied]))
      assert(!result.commands.exists(_.isInstanceOf[Command.ExecuteTool]))

  runtime.test("malformed arguments never reach the tool body and are never started"): rt =>
    for
      s <- shop
      model <- ScriptedModel[IO](
        Reply.toolCalls("", call("c1", "lookup_order", "order" -> "A-17".asJson)),
        Reply.text("Which order?")
      )
      result <- rt.runToEnd(agent(model, Vector(s.lookup)), hello)
      lookups <- s.lookups.get
      calls <- model.calls
    yield
      assertEquals(lookups, 0)
      assert(!result.observations.exists(_.isInstanceOf[Observation.ToolStarted]))
      assert(calls(1).request.messages.exists {
        case Message.ToolResult(_, _, ToolResultContent.Error(m)) =>
          m.startsWith("invalid arguments for tool 'lookup_order'")
        case _ => false
      })
      assertEquals(result.outcome, Outcome.Succeeded("Which order?"))

  runtime.test("a retryable model failure is retried and counts as a model call"): rt =>
    for
      model <- ScriptedModel[IO](Reply.failure("overloaded", retryable = true), Reply.text("Hello."))
      result <- rt.runToEnd(agent(model, Vector.empty), hello)
    yield
      assertEquals(result.outcome, Outcome.Succeeded("Hello."))
      assertEquals(result.state.modelCalls, 2)

  runtime.test("a run that fails still completes its result"): rt =>
    for
      model <- ScriptedModel[IO](Reply.failure("invalid api key", retryable = false))
      result <- rt.runToEnd(agent(model, Vector.empty), hello)
    yield assertEquals(
      result.outcome,
      Outcome.Failed(RunError.ModelFailure(ModelError("invalid api key", retryable = false), 1))
    )

  // ---- cancellation ----

  runtime.test(
    "an approved refund queued behind a running tool never runs after a cancel, and is not unknown"
  ): rt =>
    for
      s <- shop
      lookupStarted <- Deferred[IO, Unit]
      slowLookup = Tool.readOnly[IO, OrderId, Order]("lookup_order", "d", schema)(_ =>
        lookupStarted.complete(()) *> IO.never
      )
      model <- ScriptedModel[IO](Reply.toolCalls("", lookupA17, refundA17))
      oneSlot = Budget.default.copy(maxConcurrentTools = 1)
      a = agent(model, Vector(slowLookup, s.refund), Some(Approver.allowAll[IO]), oneSlot)
      result <- rt.start(a, hello).use { h =>
        // The refund is approved, but the only execution slot is held by the lookup, so it stays queued.
        awaitEvent(h)(_.isInstanceOf[RunEvent.ApprovalGranted]) *> lookupStarted.get *> h.cancel *> h.result
      }
      refunds <- s.refunds.get
    yield
      assertEquals(result.outcome, Outcome.Cancelled(CancelSource.Caller))
      assertEquals(refunds, Vector.empty)
      assert(!result.commands.exists {
        case Command.ExecuteTool(_, c) => c == refundA17
        case _ => false
      })
      // (The case of an issued but not yet started tool is in sig.runtime.StartBoundarySuite.)
      assertEquals(
        result.state.unknownOutcomes.map(_.call),
        Vector(lookupA17),
        "only the lookup, which had started, is unknown"
      )
      assertEquals(result.state.unresolvedSideEffects, Vector.empty)

  runtime.test("cancelling while awaiting approval aborts the request; nothing runs"): rt =>
    for
      s <- shop
      approver <- ScriptedApprover[IO]() // never answers
      model <- ScriptedModel[IO](Reply.toolCalls("", refundA17))
      result <- rt.start(agent(model, Vector(s.refund), Some(approver)), hello).use { h =>
        awaitEvent(h)(_.isInstanceOf[RunEvent.ApprovalRequested]) *> h.cancel *> h.result
      }
      refunds <- s.refunds.get
    yield
      assertEquals(result.outcome, Outcome.Cancelled(CancelSource.Caller))
      assertEquals(refunds, Vector.empty)
      assert(result.commands.exists(_.isInstanceOf[Command.Abort]))
      assert(result.state.phase match
        case Phase.Finished(_, aborted) => aborted.exists(_.isInstanceOf[InFlight.Approval])
        case _ => false)

  runtime.test("a cancelled tool's per-call resource is released, and the model stream is closed"): rt =>
    for
      acquired <- Ref[IO].of(0)
      released <- Ref[IO].of(0)
      started <- Deferred[IO, Unit]
      slow = Tool.readOnly[IO, OrderId, Order]("lookup_order", "d", schema)(_ =>
        Resource
          .make(acquired.update(_ + 1))(_ => released.update(_ + 1))
          .use(_ => started.complete(()) *> IO.never)
      )
      model <- ScriptedModel[IO](Reply.toolCalls("", lookupA17))
      result <- rt.start(agent(model, Vector(slow)), hello).use(h => started.get *> h.cancel *> h.result)
      counts <- (acquired.get, released.get).tupled
      open <- model.openStreams
    yield
      assertEquals(result.outcome, Outcome.Cancelled(CancelSource.Caller))
      assertEquals(counts, (1, 1))
      assertEquals(open, 0)

  test("a consumer that takes three events and leaves cancels the run as ConsumerGone"):
    val program = SigRuntime.resource[IO]().use { rt =>
      for
        model <- ScriptedModel[IO](Reply.text("one two three four five six").withChunkDelay(1.second))
        allocated <- rt.start(agent(model, Vector.empty), hello).allocated
        (handle, release) = allocated
        taken <- handle.events.take(3).compile.toVector
        _ <- release
        result <- handle.result
        open <- model.openStreams
      yield (taken.size, result.outcome, result.events.last, open)
    }
    TestControl.executeEmbed(program).map { (taken, outcome, last, open) =>
      assertEquals(taken, 3)
      assertEquals(outcome, Outcome.Cancelled(CancelSource.ConsumerGone))
      // Recorded, although the departed consumer could not receive it.
      assertEquals(last, RunEvent.RunFinished(Outcome.Cancelled(CancelSource.ConsumerGone)))
      assertEquals(open, 0)
    }

  test("Stream.take on run() cancels the run and releases everything"):
    val program = SigRuntime.resource[IO]().use { rt =>
      for
        model <- ScriptedModel[IO](Reply.text("a b c d e f g h").withChunkDelay(1.second))
        taken <- rt.run(agent(model, Vector.empty), hello).take(2).compile.toVector
        open <- model.openStreams
      yield (taken.size, open)
    }
    TestControl.executeEmbed(program).assertEquals((2, 0))

  // ---- deadlines and backpressure ----

  test("a deadline stops the run at exactly the deadline, mid-stream"):
    val program = SigRuntime.resource[IO]().use { rt =>
      for
        model <- ScriptedModel[IO](Reply.text("slow slow slow slow").withChunkDelay(1.minute))
        start <- IO.monotonic
        result <- rt.runToEnd(
          agent(model, Vector.empty, budget = Budget.default.copy(deadline = 10.seconds)),
          hello
        )
        end <- IO.monotonic
        open <- model.openStreams
      yield (result.outcome, end - start, open)
    }
    TestControl
      .executeEmbed(program)
      .assertEquals(
        (Outcome.Stopped(StopReason.BudgetExhausted(BudgetLimit.WallTime)), 10.seconds, 0)
      )

  test("a consumer that never pulls cannot block termination: the deadline still ends the run"):
    val program = SigRuntime.resource[IO](RuntimeConfig(eventBuffer = 1, inputBuffer = 1)).use { rt =>
      for
        model <- ScriptedModel[IO](Reply.text(Vector.fill(50)("word").mkString(" ")).withChunkDelay(1.second))
        result <- rt
          .start(agent(model, Vector.empty, budget = Budget.default.copy(deadline = 5.seconds)), hello)
          .use(_.result) // never touches events
        now <- IO.monotonic
      yield (result.outcome, now)
    }
    TestControl.executeEmbed(program).map { (outcome, now) =>
      assertEquals(outcome, Outcome.Stopped(StopReason.BudgetExhausted(BudgetLimit.WallTime)))
      assertEquals(now, 5.seconds)
    }

  runtime.test("bounded buffers backpressure the provider when the consumer stops pulling"): _ =>
    SigRuntime.resource[IO](RuntimeConfig(eventBuffer = 1, inputBuffer = 1)).use { rt =>
      for
        emitted <- Ref[IO].of(0)
        endless: ChatModel[IO] = _ =>
          Stream
            .repeatEval(emitted.update(_ + 1).as(ModelStreamEvent.Chunk(ModelChunk.Text("x"))))
            .covary[IO]
        result <- rt.start(agent(endless, Vector.empty), hello).use { h =>
          IO.sleep(200.millis) *> emitted.get.flatTap(_ => h.cancel) <* h.result
        }
      yield assert(result <= 8, s"the provider ran ahead by $result chunks")
    }

  // ---- ordering and ownership ----

  runtime.test("with one slot, tools in a batch run one at a time, in the model's order"): rt =>
    for
      active <- Ref[IO].of(0)
      maxActive <- Ref[IO].of(0)
      order <- Ref[IO].of(Vector.empty[String])
      tracked = Tool.readOnly[IO, OrderId, Order]("lookup_order", "d", schema)(o =>
        (active.updateAndGet(_ + 1).flatMap(n => maxActive.update(_.max(n))) *> order.update(
          _ :+ o.orderId
        ) *>
          IO.sleep(5.millis) *> active.update(_ - 1)).as(Order(o.orderId, "ok"))
      )
      calls = (1 to 4).map(i => call(s"c$i", "lookup_order", "orderId" -> s"O-$i".asJson))
      model <- ScriptedModel[IO](Reply.toolCalls("", calls*), Reply.text("ok"))
      result <- rt.runToEnd(
        agent(model, Vector(tracked), budget = Budget.default.copy(maxConcurrentTools = 1)),
        hello
      )
      peak <- maxActive.get
      seen <- order.get
    yield
      assertEquals(peak, 1)
      assertEquals(seen, Vector("O-1", "O-2", "O-3", "O-4"))
      val started = result.events.collect { case RunEvent.ToolExecutionStarted(id, _) => id }
      val requested = result.commands.collect { case Command.ExecuteTool(id, _) => id }
      assertEquals(started, requested)

  runtime.test("the event stream has a single consumer: a second subscription fails, the first is intact"):
    rt =>
      for
        model <- ScriptedModel[IO](Reply.text("Hello there."))
        both <- rt.start(agent(model, Vector.empty), hello).use { h =>
          (h.events.compile.toVector, h.events.compile.toVector.attempt).tupled
        }
      yield
        val (first, second) = both
        assertEquals(first.last, RunEvent.RunFinished(Outcome.Succeeded("Hello there.")))
        assert(second.left.exists(_.isInstanceOf[IllegalStateException]))

  runtime.test("the runtime rejects buffers smaller than one"): _ =>
    SigRuntime.resource[IO](RuntimeConfig(0, 1)).use_.attempt.map {
      case Left(InvalidRuntimeConfig(_, problems)) =>
        assertEquals(problems, Vector(RuntimeConfigProblem.BufferBelowOne))
      case other => fail(s"expected InvalidRuntimeConfig, got $other")
    }
