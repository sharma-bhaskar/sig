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

import cats.effect.{IO, Ref, Resource}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import io.circe.{Codec, Json}
import io.circe.syntax.*
import munit.CatsEffectSuite
import sig.machine.*
import sig.model.*
import sig.runtime.*

import scala.concurrent.duration.*

/**
 * Cancellation, resource finalization and abandonment (increment 8), end to end with the scripted model and
 * harmless in-memory tools, under `TestControl` (virtual time, deterministic schedules).
 */
class CancellationSuite extends CatsEffectSuite:

  final case class Job(id: String) derives Codec.AsObject

  private val schema = Json.obj("type" -> "object".asJson)
  private val hello = Vector(Message.User("Go."))

  private def job(id: String, tool: String = "work"): ToolCall =
    ToolCall(CallId(id), ToolName(tool), Job(id).asJson)

  /** What tool bodies did, and when (virtual time). */
  private final class Log(val entries: Ref[IO, Vector[(String, FiniteDuration)]]):
    def note(what: String): IO[Unit] = IO.monotonic.flatMap(t => entries.update(_ :+ (what -> t)))
    def get: IO[Vector[(String, FiniteDuration)]] = entries.get
    def times(what: String): IO[Vector[FiniteDuration]] = get.map(_.collect { case (`what`, t) => t })

  private def log: IO[Log] = Ref[IO].of(Vector.empty[(String, FiniteDuration)]).map(Log(_))

  /** Cooperative: holds a per-call resource and waits until cancelled. */
  private def cooperative(l: Log, name: String = "work", effect: ToolEffect = ToolEffect.ReadOnly) =
    val body = (j: Job) =>
      Resource
        .make(l.note(s"acquire ${j.id}"))(_ => l.note(s"release ${j.id}"))
        .use(_ => l.note(s"start ${j.id}") *> IO.never[Job])
    effect match
      case ToolEffect.ReadOnly => Tool.readOnly[IO, Job, Job](name, "waits", schema)(body)
      case ToolEffect.SideEffecting =>
        Tool.sideEffecting[IO, Job, Job](name, "waits", schema)(body).withPolicy(ToolPolicy.Auto)

  /** Non-cooperative: ignores cancellation for `busy`, then finishes normally. */
  private def stubborn(
      l: Log,
      busy: FiniteDuration,
      name: String = "work",
      effect: ToolEffect = ToolEffect.ReadOnly
  ) =
    val body = (j: Job) =>
      l.note(s"start ${j.id}") *> IO.uncancelable(_ => IO.sleep(busy) *> l.note(s"end ${j.id}")).as(j)
    effect match
      case ToolEffect.ReadOnly => Tool.readOnly[IO, Job, Job](name, "busy", schema)(body)
      case ToolEffect.SideEffecting =>
        Tool.sideEffecting[IO, Job, Job](name, "busy", schema)(body).withPolicy(ToolPolicy.Auto)

  private def agent(
      model: ChatModel[IO],
      tools: Vector[Tool[IO, ?, ?]],
      maxConcurrent: Int = 4,
      approver: Option[Approver[IO]] = None,
      deadline: FiniteDuration = 2.minutes
  ): Agent[IO] =
    Agent
      .of[IO](
        model,
        tools,
        approver,
        None,
        Budget.default.copy(maxConcurrentTools = maxConcurrent, deadline = deadline)
      )
      .fold(e => throw e, identity)

  private def virtual[A](config: RuntimeConfig = RuntimeConfig.default)(
      program: SigRuntime[IO] => IO[A]
  ): IO[A] =
    TestControl.executeEmbed(SigRuntime.resource[IO](config).use(program))

  private def statusOf(r: RunResult, id: String): Option[ExecutionStatus] =
    r.state.executions.find(_.call.id.value == id).map(_.status)

  /** Cancels `after` from now, in the background. */
  private def cancelAfter(h: RunHandle[IO], after: FiniteDuration): IO[Unit] =
    (IO.sleep(after) *> h.cancel).start.void

  // ---- cooperative cancellation ----

  test(
    "cooperative cancellation: the body stops at once, its resource is released, and nothing is abandoned"
  ):
    virtual() { rt =>
      for
        l <- log
        model <- ScriptedModel[IO](Reply.toolCalls("", job("a"), job("b")))
        a = agent(model, Vector(cooperative(l)))
        result <- rt.start(a, hello).use(h => cancelAfter(h, 3.seconds) *> h.result)
        at <- IO.monotonic
        entries <- l.get
        active <- rt.activeToolBodies
      yield
        assertEquals(result.outcome, Outcome.Cancelled(CancelSource.Caller))
        assertEquals(at, 3.seconds, "no grace period is spent on a body that stops")
        assertEquals(entries.count(_._1.startsWith("release")), 2)
        assertEquals(active, 0L)
        assertEquals(
          result.state.executions.map(_.status).toSet,
          Set(ExecutionStatus.Terminated(ToolOutcome.Unknown(UnknownReason.AbortedInFlight)))
        )
        assertEquals(result.state.abandonedRunning, Vector.empty)
    }

  test("cancellation while awaiting approval: no execution exists, and the run is settled immediately"):
    virtual() { rt =>
      for
        approver <- ScriptedApprover[IO]() // never answers
        l <- log
        model <- ScriptedModel[IO](Reply.toolCalls("", job("r", "refund")))
        refund = Tool.sideEffecting[IO, Job, Job]("refund", "d", schema)(j => l.note("refund").as(j))
        a = agent(model, Vector(refund), approver = Some(approver))
        both <- rt.start(a, hello).use(h => cancelAfter(h, 1.second) *> (h.result, h.settled).tupled)
        entries <- l.get
      yield
        val (result, settled) = both
        assertEquals(result.outcome, Outcome.Cancelled(CancelSource.Caller))
        assertEquals(entries, Vector.empty)
        assertEquals(result.state.executions, Vector.empty)
        assertEquals(settled, result)
    }

  test("cancellation during provider streaming closes the stream and records the partial call as estimated"):
    virtual() { rt =>
      for
        model <- ScriptedModel[IO](Reply.text("one two three four five six").withChunkDelay(1.second))
        result <- rt
          .start(agent(model, Vector.empty), hello)
          .use(h => cancelAfter(h, 2500.millis) *> h.result)
        open <- model.openStreams
      yield
        assertEquals(result.outcome, Outcome.Cancelled(CancelSource.Caller))
        assertEquals(open, 0)
        assertEquals(result.events.collect { case RunEvent.TextDelta(_, t) => t }, Vector("one ", "two "))
        assert(result.state.ledger.last.report.isInstanceOf[UsageReport.Estimated])
    }

  // ---- non-cooperative tools ----

  test(
    "grace-period expiry: a non-cooperative body is abandoned, the run ends, and its late settlement changes nothing"
  ):
    virtual(RuntimeConfig.default.copy(cancelGrace = 5.seconds)) { rt =>
      for
        l <- log
        model <- ScriptedModel[IO](Reply.toolCalls("", job("r", "refund")))
        a = agent(model, Vector(stubborn(l, 60.seconds, "refund", ToolEffect.SideEffecting)))
        handle <- rt.start(a, hello).allocated
        (h, release) = handle
        _ <- cancelAfter(h, 1.second)
        result <- h.result
        resultAt <- IO.monotonic
        activeAfterRun <- rt.activeToolBodies
        settled <- h.settled
        settledAt <- IO.monotonic
        activeAfterSettle <- rt.activeToolBodies
        _ <- release
        modelCalls <- model.calls
      yield
        val call = job("r", "refund")
        // The run ends after the grace period, not after the body.
        assertEquals(resultAt, 6.seconds)
        assertEquals(result.outcome, Outcome.Cancelled(CancelSource.Caller))
        assertEquals(statusOf(result, "r"), Some(ExecutionStatus.Abandoned(UnknownReason.AbortedInFlight)))
        assertEquals(result.state.unresolvedSideEffects.map(_.call), Vector(call))
        assertEquals(activeAfterRun, 1L, "an abandoned body still holds its runtime permit")
        // The body stops at 60s: recorded as a late settlement, nothing else changes.
        assertEquals(settledAt, 60.seconds)
        assertEquals(activeAfterSettle, 0L)
        assertEquals(
          statusOf(settled, "r"),
          Some(ExecutionStatus.Terminated(ToolOutcome.Succeeded(Job("r").asJson)))
        )
        assertEquals(settled.state.lateSettlements.map(_.call), Vector(call))
        assertEquals(settled.state.unresolvedSideEffects, Vector.empty)
        assertEquals(settled.outcome, result.outcome)
        assertEquals(settled.state.phase, result.state.phase)
        assertEquals(settled.state.transcript, result.state.transcript)
        assertEquals((settled.commands, settled.events), (result.commands, result.events))
        assertEquals(modelCalls.size, 1, "the run was not restarted")
        assertEquals(Machine.run(a.spec, settled.observations), settled.trace)
    }

  test("an uninterruptible tool is never sent a cancellation and is waited for: the run's end is unbounded"):
    virtual(RuntimeConfig.default.copy(cancelGrace = 1.second)) { rt =>
      for
        l <- log
        model <- ScriptedModel[IO](Reply.toolCalls("", job("u")))
        // A cancelable sleep: it would stop at once if Sig cancelled it.
        slow = Tool
          .readOnly[IO, Job, Job]("work", "d", schema)(j => IO.sleep(30.seconds) *> l.note("end").as(j))
          .withCancellation(CancellationMode.Uninterruptible)
        result <- rt.start(agent(model, Vector(slow)), hello).use(h => cancelAfter(h, 1.second) *> h.result)
        at <- IO.monotonic
        ends <- l.times("end")
      yield
        assertEquals(ends, Vector(30.seconds))
        assertEquals(at, 30.seconds)
        assertEquals(
          statusOf(result, "u"),
          Some(ExecutionStatus.Terminated(ToolOutcome.Succeeded(Job("u").asJson)))
        )
        assertEquals(result.outcome, Outcome.Cancelled(CancelSource.Caller))
    }

  test("Agent.of rejects a timeout on an uninterruptible tool"):
    val model: ChatModel[IO] = _ => fs2.Stream.empty
    val t = Tool
      .readOnly[IO, Job, Job]("work", "d", schema)(IO.pure)
      .withCancellation(CancellationMode.Uninterruptible)
      .withTimeout(1.second)
    assertEquals(
      Agent.of[IO](model, Vector(t)).left.map(_.problems),
      Left(Vector(AgentProblem.TimeoutOnUninterruptible(Vector(ToolName("work")))))
    )

  // ---- concurrency permits ----

  test("run-level permits: an abandoned body keeps its slot until it terminates, even in the next batch"):
    virtual(RuntimeConfig.default.copy(cancelGrace = 1.second)) { rt =>
      for
        l <- log
        model <- ScriptedModel[IO](
          Reply.toolCalls("", job("c1")), // c1 times out at 1s, is abandoned at 2s, stops at 10s
          Reply.toolCalls("", job("c2", "quick")),
          Reply.text("done")
        )
        quick = Tool.readOnly[IO, Job, Job]("quick", "d", schema)(j => l.note(s"start ${j.id}").as(j))
        a = agent(model, Vector(stubborn(l, 10.seconds).withTimeout(1.second), quick), maxConcurrent = 1)
        result <- rt.runToEnd(a, hello)
        starts <- l.times("start c2")
        calls <- model.calls
      yield
        assertEquals(result.outcome, Outcome.Succeeded("done"))
        // The model heard about c1 at 2s, but c2 could start only when c1 really stopped.
        assertEquals(starts, Vector(10.seconds))
        assert(calls(1).request.messages.exists {
          case Message.ToolResult(_, _, ToolResultContent.OutcomeUnknown(UnknownReason.Abandoned)) => true
          case _ => false
        })
        assertEquals(
          result.events.collect {
            case e: RunEvent.ToolCancellationRequested => "requested"
            case e: RunEvent.ToolAbandoned => "abandoned"
            case e: RunEvent.ToolTerminated => "terminated"
          },
          Vector("requested", "abandoned", "terminated")
        )
        assertEquals(result.state.lateSettlements.map(_.call.id.value), Vector("c1"))
        assertEquals(Machine.run(a.spec, result.observations), result.trace)
    }

  test(
    "runtime-level permits: abandoned bodies cannot accumulate across runs; a waiting start never runs after its run ends"
  ):
    virtual(RuntimeConfig.default.copy(cancelGrace = 1.second, maxToolBodies = 1)) { rt =>
      for
        l <- log
        modelA <- ScriptedModel[IO](Reply.toolCalls("", job("a")))
        runA = agent(modelA, Vector(stubborn(l, 60.seconds)))
        resultA <- rt.start(runA, hello).use(h => cancelAfter(h, 1.second) *> h.result) // abandoned at 2s
        activeAfterA <- rt.activeToolBodies
        // Run B wants a tool while A's abandoned body holds the only permit; B's deadline is 20s.
        modelB <- ScriptedModel[IO](Reply.toolCalls("", job("b", "quick")))
        quick = Tool.readOnly[IO, Job, Job]("quick", "d", schema)(j => l.note(s"start ${j.id}").as(j))
        resultB <- rt.runToEnd(agent(modelB, Vector(quick), deadline = 20.seconds), hello)
        _ <- IO.sleep(2.minutes) // well past the moment A's body frees the permit
        startsB <- l.times("start b")
        activeLater <- rt.activeToolBodies
      yield
        assertEquals(statusOf(resultA, "a"), Some(ExecutionStatus.Abandoned(UnknownReason.AbortedInFlight)))
        assertEquals(activeAfterA, 1L)
        assertEquals(resultB.outcome, Outcome.Stopped(StopReason.BudgetExhausted(BudgetLimit.WallTime)))
        // B's call was issued but never started, so it is not unknown, and it never runs later either.
        assert(resultB.commands.exists(_.isInstanceOf[Command.ExecuteTool]))
        assertEquals(resultB.state.executions, Vector.empty)
        assertEquals(resultB.state.unknownOutcomes, Vector.empty)
        assertEquals(startsB, Vector.empty)
        assertEquals(activeLater, 0L)
    }

  // ---- terminal decisions ----

  test("no tool starts after the terminal decision: queued calls are never sent, started ones are stopped"):
    virtual() { rt =>
      for
        l <- log
        calls = Vector(job("c1"), job("c2"), job("c3"))
        model <- ScriptedModel[IO](Reply.toolCalls("", calls*))
        a = agent(model, Vector(cooperative(l)), maxConcurrent = 1)
        result <- rt.start(a, hello).use(h => cancelAfter(h, 2.seconds) *> h.result)
        _ <- IO.sleep(1.minute)
        entries <- l.get
      yield
        assertEquals(entries.collect { case (w, _) if w.startsWith("start") => w }, Vector("start c1"))
        assertEquals(result.commands.count(_.isInstanceOf[Command.ExecuteTool]), 1)
        assertEquals(result.state.executions.map(_.call.id.value), Vector("c1"))
    }

  test("cancellation while the event queue is full still finishes, finalizes and records RunFinished"):
    virtual(RuntimeConfig(eventBuffer = 1, inputBuffer = 1)) { rt =>
      for
        l <- log
        delivered <- Ref[IO].of(Vector.empty[RunEvent])
        quick = Tool.readOnly[IO, Job, Job]("quick", "d", schema)(j =>
          IO.sleep(j.id.drop(1).toInt.seconds).as(j)
        )
        calls = Vector(job("c1"), job("q1", "quick"), job("q2", "quick"), job("q3", "quick"))
        model <- ScriptedModel[IO](Reply.toolCalls("", calls*))
        a = agent(model, Vector(cooperative(l), quick))
        c1Started = (e: RunEvent) =>
          e match
            case RunEvent.ToolExecutionStarted(_, c) => c.id.value == "c1"
            case _ => false
        result <- rt.start(a, hello).use { h =>
          // The consumer stops pulling, for good, once c1 is running. The quick tools' events then fill the
          // one-slot channel, and the sequencer is blocked publishing when the cancel arrives at 5s.
          h.events
            .evalTap(e => delivered.update(_ :+ e))
            .evalMap(e => IO.never.whenA(c1Started(e)))
            .compile
            .drain
            .start *> cancelAfter(h, 5.seconds) *> h.result
        }
        at <- IO.monotonic
        got <- delivered.get
        entries <- l.get
        open <- model.openStreams
      yield
        assertEquals(at, 5.seconds)
        assertEquals(result.outcome, Outcome.Cancelled(CancelSource.Caller))
        // Recorded in full, though never delivered.
        assertEquals(result.events.last, RunEvent.RunFinished(Outcome.Cancelled(CancelSource.Caller)))
        assert(!got.exists(_.isInstanceOf[RunEvent.RunFinished]))
        assert(got.size < result.events.size)
        assert(entries.exists(_._1 == "release c1"), "the running body was stopped and its resource released")
        assertEquals(open, 0)
    }

  // ---- runtime shutdown ----

  test(
    "runtime shutdown with an active run and an abandoned body: both are recorded; shutdown waits for the body"
  ):
    val program =
      for
        l <- log
        allocated <- SigRuntime.resource[IO](RuntimeConfig.default.copy(cancelGrace = 1.second)).allocated
        (rt, shutdown) = allocated
        // Run A: its side effect is abandoned at 2s and keeps running until 30s.
        modelA <- ScriptedModel[IO](Reply.toolCalls("", job("a", "refund")))
        handleA <- rt
          .start(agent(modelA, Vector(stubborn(l, 30.seconds, "refund", ToolEffect.SideEffecting))), hello)
          .allocated
        (a, releaseA) = handleA
        _ <- cancelAfter(a, 1.second)
        resultA <- a.result
        // Run B: still active, with a cooperative side effect running, when the runtime shuts down at 10s.
        modelB <- ScriptedModel[IO](Reply.toolCalls("", job("b", "lock")))
        handleB <- rt
          .start(agent(modelB, Vector(cooperative(l, "lock", ToolEffect.SideEffecting))), hello)
          .allocated
        (b, releaseB) = handleB
        _ <- IO.sleep(8.seconds)
        t0 <- IO.monotonic
        _ <- shutdown
        t1 <- IO.monotonic
        resultB <- b.result
        settledA <- a.settled
        _ <- releaseB *> releaseA
        entries <- l.get
      yield (t1 - t0, resultA, settledA, resultB, entries)
    TestControl.executeEmbed(program).map { (shutdownTook, resultA, settledA, resultB, entries) =>
      // Shutdown is not bounded by Sig: it lasted until the uninterruptible part of A's body ended.
      assertEquals(shutdownTook, 20.seconds)
      assertEquals(resultA.outcome, Outcome.Cancelled(CancelSource.Caller))
      assertEquals(statusOf(resultA, "a"), Some(ExecutionStatus.Abandoned(UnknownReason.AbortedInFlight)))
      assertEquals(
        statusOf(settledA, "a"),
        Some(ExecutionStatus.Terminated(ToolOutcome.Succeeded(Job("a").asJson)))
      )
      assertEquals(settledA.outcome, resultA.outcome)
      // B's body was cancelled by the shutdown: B stops on the unknown side effect, which stays unresolved.
      assertEquals(
        resultB.outcome,
        Outcome.Stopped(
          StopReason
            .UnknownToolOutcome(job("b", "lock"), ToolEffect.SideEffecting, UnknownReason.AbortedInFlight)
        )
      )
      assertEquals(resultB.state.unresolvedSideEffects.map(_.call.id.value), Vector("b"))
      assert(entries.exists(_._1 == "release b"))
    }

  test("settled still completes when the runtime shuts down the instant the run ends"):
    val program =
      for
        l <- log
        allocated <- SigRuntime.resource[IO](RuntimeConfig.default.copy(cancelGrace = 1.second)).allocated
        (rt, shutdown) = allocated
        model <- ScriptedModel[IO](Reply.toolCalls("", job("a")))
        handle <- rt.start(agent(model, Vector(stubborn(l, 10.seconds))), hello).allocated
        (h, release) = handle
        _ <- cancelAfter(h, 1.second)
        result <- h.result
        _ <- release *> shutdown // the keeper may not even have run yet
        settled <- h.settled
      yield (statusOf(result, "a"), statusOf(settled, "a"), settled.outcome == result.outcome)
    TestControl
      .executeEmbed(program)
      .assertEquals(
        (
          Some(ExecutionStatus.Abandoned(UnknownReason.AbortedInFlight)),
          Some(ExecutionStatus.Terminated(ToolOutcome.Succeeded(Job("a").asJson))),
          true
        )
      )
