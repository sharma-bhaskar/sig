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

import cats.effect.{Async, Deferred, Fiber, Outcome as Exit, Poll, Ref, Resource}
import cats.effect.instances.spawn.parallelForGenSpawn
import cats.effect.std.{Queue, Supervisor}
import cats.effect.syntax.all.*
import cats.syntax.all.*
import fs2.Stream
import fs2.concurrent.Channel
import sig.machine.*
import sig.model.*

/**
 * The sequential live interpreter (ARCHITECTURE.md section 4): it performs the machine's commands and feeds
 * the results back as observations.
 *
 * Structure of one run:
 *
 *   - **Sequencer** (one fiber): the only code that calls `Machine.transition` and the only holder of the
 *     state. It takes one input at a time, journals it, applies the transition, dispatches the commands and
 *     publishes the events. Its order is the journal's order.
 *   - **Workers**: the model call, one launcher per `ExecuteTool` (the machine bounds how many are issued at
 *     once by `maxConcurrentTools`), an approval worker, and the deadline timer. Workers never touch the
 *     state; they send observations to the sequencer through a bounded queue.
 *   - **Control path**: cancel, deadline and interpreter errors complete a `Deferred` that the sequencer
 *     races against its queue and against event publishing, so termination never waits for queue or channel
 *     space.
 *
 * The execution-start boundary is the sequencer's acceptance of `ToolStarted` (ARCHITECTURE.md section 4.4).
 * A tool body starts only after it. A cancel accepted first means the body never runs, and the machine knows
 * it; a start accepted first means the body may have run, and the machine treats it so.
 */
private[runtime] object Interpreter:

  /**
   * Test-only fault injection and scheduling. `beforeDispatch` runs in the sequencer; `beforeStartRequest`
   * and `beforeBody` run in a tool's launcher, just before it asks to start and just after the start was
   * accepted (and are cancelable), so tests can place a cancel on either side of the start boundary.
   */
  final case class Hooks[F[_]](
      beforeDispatch: Command => Option[F[Unit]],
      beforeStartRequest: CommandId => Option[F[Unit]] = (_: CommandId) => None,
      beforeBody: CommandId => Option[F[Unit]] = (_: CommandId) => None
  )

  object Hooks:
    def none[F[_]]: Hooks[F] = Hooks(_ => None)

  private enum Input[F[_]]:
    case Observed(observation: Observation)

    /** A tool worker asks to start the body of `command`; the reply says whether the machine accepted it. */
    case StartRequest(command: CommandId, reply: Deferred[F, Boolean])

  private enum Control:
    case Cancel(source: CancelSource)
    case Deadline
    case Crash(error: Throwable)

  /** The sequencer's private loop state. */
  private final case class Loop(
      state: RunState,
      sequence: Long,
      journal: Vector[JournalEntry],
      commands: Vector[Command],
      events: Vector[RunEvent],
      delivering: Boolean
  ):
    def trace: Trace = Trace(state, commands, events)

  private object Loop:
    val initial: Loop =
      Loop(RunState.initial, 0L, Vector.empty, Vector.empty, Vector.empty, delivering = true)

  def start[F[_]](
      agent: Agent[F],
      input: Vector[Message],
      config: RuntimeConfig,
      toolSupervisor: Supervisor[F],
      hooks: Hooks[F]
  )(using F: Async[F]): Resource[F, RunHandle[F]] =
    for
      runSupervisor <- Supervisor[F](await = false)
      run <- Resource.eval(Run.create(agent, input, config, toolSupervisor, runSupervisor, hooks))
      _ <- Resource.make(runSupervisor.supervise(run.sequencer))(fiber =>
        run.signal(Control.Cancel(CancelSource.ConsumerGone)) *> fiber.join.void
      )
    yield run.handle

  private final class Run[F[_]](
      agent: Agent[F],
      input: Vector[Message],
      toolSupervisor: Supervisor[F],
      runSupervisor: Supervisor[F],
      hooks: Hooks[F],
      inputs: Queue[F, Input[F]],
      approvalWork: Queue[F, Command.RequestApproval],
      channel: Channel[F, RunEvent],
      control: Deferred[F, Control],
      finished: Deferred[F, Either[Throwable, RunResult]],
      snapshot: Ref[F, Loop],
      modelCall: Ref[F, Option[Fiber[F, Throwable, Unit]]],
      launchers: Ref[F, Map[CommandId, Fiber[F, Throwable, Unit]]],
      runningTools: Ref[F, Map[CommandId, Fiber[F, Throwable, ToolOutcome]]],
      bodiesActive: Ref[F, Int],
      subscribed: Ref[F, Boolean]
  )(using F: Async[F]):
    private val spec = agent.spec
    private val approver = Approver.guarded(agent.approver)

    val handle: RunHandle[F] = new RunHandle[F]:
      def events = Stream.eval(subscribed.getAndSet(true)).flatMap { already =>
        if already then
          Stream.raiseError(IllegalStateException("the run's events have already been consumed"))
        else channel.stream
      }
      def result = finished.get.rethrow
      def cancel = signal(Control.Cancel(CancelSource.Caller))

    def signal(c: Control): F[Unit] = control.complete(c).void

    // ---- the sequencer ----

    /** Runs the loop, then tears down and completes the result on every exit path. */
    def sequencer: F[Unit] =
      val body = F.bracketCase(startWorkers)(_ => loop(Loop.initial, Some(Observation.Started(input)))) {
        (workers, exit) =>
          teardown(workers) *> channel.close.void *> (exit match
            case Exit.Succeeded(result) => result.flatMap(r => finished.complete(Right(r)).void)
            case Exit.Errored(e) => fail(e)
            case Exit.Canceled() => fail(IllegalStateException("the run was cancelled from outside")))
      }
      body.void.guarantee(fail(IllegalStateException("the run ended without a result")))

    private def fail(cause: Throwable): F[Unit] =
      snapshot.get.flatMap { l =>
        val unresolved = InterpreterFailure.unresolvedIn(spec, l.state)
        finished.complete(Left(InterpreterFailure(l.trace, l.journal, unresolved, cause))).void
      }

    /**
     * `first` is accepted before reading any input (the `Started` observation). The loop ends when the
     * machine finishes the run; a crash on the control path raises.
     */
    private def loop(current: Loop, first: Option[Observation]): F[RunResult] =
      if current.state.isFinished then F.pure(RunResult(current.trace, current.journal))
      else
        first match
          case Some(obs) => accept(current, obs).flatMap(loop(_, None))
          case None =>
            next
              .flatMap {
                case Left(Control.Cancel(source)) => accept(current, Observation.CancelRequested(source))
                case Left(Control.Deadline) => accept(current, Observation.DeadlineReached)
                case Left(Control.Crash(error)) => F.raiseError(error)
                case Right(Input.Observed(obs)) => accept(current, obs)
                case Right(Input.StartRequest(cmd, reply)) =>
                  accept(current, Observation.ToolStarted(cmd))
                    .flatTap(l => reply.complete(hasStarted(l.state, cmd)))
              }
              .flatMap(loop(_, None))

    /** Control first: once set, nothing else is read. */
    private def next: F[Either[Control, Input[F]]] =
      control.tryGet.flatMap {
        case Some(c) => F.pure(Left(c))
        case None => F.race(control.get, inputs.take)
      }

    /**
     * Journal, transition, dispatch, publish. The only place the state changes. The snapshot is updated
     * before any command is dispatched, so an interpreter failure from here on still sees this observation
     * (and so every tool start it accepted).
     */
    private def accept(current: Loop, obs: Observation): F[Loop] =
      for
        now <- F.realTime
        t = Machine.transition(spec, current.state, obs)
        entry = JournalEntry(current.sequence + 1, now.toMillis, obs)
        recorded = Loop(
          t.state,
          entry.sequence,
          current.journal :+ entry,
          current.commands ++ t.commands,
          current.events ++ t.events,
          current.delivering
        )
        _ <- snapshot.set(recorded)
        _ <- t.commands.traverse_(dispatch)
        delivering <- publish(t.events, current.delivering)
        next = recorded.copy(delivering = delivering)
        _ <- snapshot.set(next)
      yield next

    /** Whether the machine, in `state`, has accepted the start of `cmd` and the run is still active. */
    private def hasStarted(state: RunState, cmd: CommandId): Boolean = state.phase match
      case Phase.AwaitingTools(batch) =>
        batch.exists {
          case BatchEntry.Executing(`cmd`, _, started) => started
          case _ => false
        }
      case _ => false

    /**
     * Hands a command to its worker. `Abort` needs no action here: it is only issued when the run finishes,
     * and the teardown that follows stops everything still in flight.
     */
    private def dispatch(command: Command): F[Unit] =
      hooks.beforeDispatch(command).getOrElse(F.unit) *> (command match
        case c: Command.CallModel =>
          val call =
            ModelObservations.of(agent.model, c).evalMap(o => inputs.offer(Input.Observed(o))).compile.drain
          runSupervisor.supervise(crashOnError(call)).flatMap(f => modelCall.set(Some(f)))
        case c: Command.ExecuteTool =>
          runSupervisor.supervise(crashOnError(launch(c))).flatMap(f => launchers.update(_ + (c.id -> f)))
        case c: Command.RequestApproval => approvalWork.offer(c)
        case _: Command.Abort => F.unit)

    /**
     * Publishes in order. While nothing is on the control path, a full channel backpressures the run, but the
     * wait is raced against the control path. After a control signal, events are offered without waiting; the
     * first one that does not fit stops delivery for good, so the consumer never sees a gap, only an early
     * end.
     */
    private def publish(events: Vector[RunEvent], delivering: Boolean): F[Boolean] =
      events.foldLeftM(delivering) { (ok, event) =>
        if !ok then F.pure(false)
        else
          control.tryGet.flatMap {
            case Some(_) => offer(event)
            case None =>
              F.race(channel.send(event), control.get).flatMap {
                case Left(sent) => F.pure(sent.isRight)
                case Right(_) => offer(event)
              }
          }
      }

    private def offer(event: RunEvent): F[Boolean] = channel.trySend(event).map(_.contains(true))

    // ---- workers ----

    private def startWorkers: F[List[Fiber[F, Throwable, Unit]]] =
      List(
        approvalWorker.foreverM[Unit],
        F.sleep(spec.budget.deadline) *> signal(Control.Deadline)
      ).traverse(w => runSupervisor.supervise(crashOnError(w)))

    private def crashOnError(work: F[Unit]): F[Unit] = work.handleErrorWith(e => signal(Control.Crash(e)))

    private def report(obs: Observation): F[Unit] = inputs.offer(Input.Observed(obs))

    private def hook(h: Option[F[Unit]]): F[Unit] = h.getOrElse(F.unit)

    /**
     * Carries out one `ExecuteTool`. Launchers run concurrently; the machine never has more than
     * `maxConcurrentTools` of them outstanding, and a slot is freed only when this launcher reports the
     * outcome, after the body has stopped.
     */
    private def launch(command: Command.ExecuteTool): F[Unit] =
      val Command.ExecuteTool(cmd, call) = command
      agent.tools.get(call.name) match
        case None =>
          report(Observation.ToolPreparationFailed(cmd, s"no implementation for '${call.name.value}'"))
        case Some(tool) =>
          tool.prepare(call.arguments) match
            // Decoding or validation failed: the body never runs, so there is no start to confirm.
            case Left(message) => report(Observation.ToolPreparationFailed(cmd, message))
            case Right(body) => startThenRun(cmd, tool, body)

    /**
     * The start handshake (ARCHITECTURE.md section 4.4), then the body with its timeout. The body runs in the
     * runtime's tool supervisor; this launcher only holds its handle.
     */
    private def startThenRun(cmd: CommandId, tool: Tool[F, ?, ?], body: F[ToolOutcome]): F[Unit] =
      Deferred[F, Boolean].flatMap { reply =>
        hook(hooks.beforeStartRequest(cmd)) *> inputs.offer(Input.StartRequest(cmd, reply)) *> F
          .uncancelable { poll =>
            poll(reply.get).flatMap {
              case false => F.unit // the run finished first: the body never runs
              case true =>
                // From here the machine counts the tool as started. A cancel landing before the body is
                // supervised (here, or in the hook) leaves a tool counted as started that never ran: an
                // over-approximation, never the reverse.
                poll(hook(hooks.beforeBody(cmd))) *> enterBody *> toolSupervisor
                  .supervise(body)
                  .flatTap(fiber => runningTools.update(_ + (cmd -> fiber)))
                  // Released only once the body has stopped. If this launcher is cancelled while waiting,
                  // the body keeps its entry, so the teardown still finds it and cancels it.
                  .flatMap(fiber => awaitBody(tool, fiber, poll))
                  .flatTap(_ => runningTools.update(_ - cmd) *> bodiesActive.update(_ - 1))
                  .flatMap(outcome => report(Observation.ToolFinished(cmd, outcome)))
            }
          }
      }

    /** Defensive check of the machine's bound: more bodies running than allowed is an interpreter failure. */
    private def enterBody: F[Unit] =
      bodiesActive.updateAndGet(_ + 1).flatMap { n =>
        F.raiseError(
          IllegalStateException(s"$n tool bodies running; the limit is ${spec.budget.maxConcurrentTools}")
        ).whenA(n > spec.budget.maxConcurrentTools)
      }

    /**
     * Waits for the body, bounded by the tool's timeout. On a timeout the body is cancelled and waited for,
     * so the outcome is reported (and the slot freed) only once it is no longer running.
     */
    private def awaitBody(
        tool: Tool[F, ?, ?],
        fiber: Fiber[F, Throwable, ToolOutcome],
        poll: Poll[F]
    ): F[ToolOutcome] =
      val exit = tool.timeout match
        case None => poll(fiber.join).map(e => (e, false))
        case Some(limit) =>
          poll(F.race(fiber.join, F.sleep(limit))).flatMap {
            case Left(e) => F.pure((e, false))
            case Right(_) => fiber.cancel *> fiber.join.map(e => (e, true))
          }
      exit.flatMap((e, timedOut) => outcomeOf(tool, e, timedOut))

    private def outcomeOf(
        tool: Tool[F, ?, ?],
        exit: Exit[F, Throwable, ToolOutcome],
        timedOut: Boolean
    ): F[ToolOutcome] =
      exit match
        case Exit.Succeeded(outcome) => outcome
        case Exit.Errored(e) =>
          F.pure(tool.spec.effect match
            case ToolEffect.ReadOnly =>
              ToolOutcome.Failed(s"tool '${tool.name.value}' failed: ${e.getMessage}")
            case ToolEffect.SideEffecting => ToolOutcome.Unknown(UnknownReason.FailedDuringExecution))
        case Exit.Canceled() if timedOut => F.pure(ToolOutcome.Unknown(UnknownReason.TimedOut))
        // Otherwise only the runtime's shutdown cancels a tool while its run is still active.
        case Exit.Canceled() => F.pure(ToolOutcome.Unknown(UnknownReason.AbortedInFlight))

    /**
     * Asks the approver, one request at a time. A failing approver gave no decision: that is reported as
     * `ApprovalUnavailable`, which authorizes nothing, and is recorded apart from a denial.
     */
    private def approvalWorker: F[Unit] =
      approvalWork.take.flatMap { case Command.RequestApproval(cmd, call) =>
        spec.tool(call.name) match
          case None =>
            report(Observation.ApprovalUnavailable(cmd, call, s"no tool spec for '${call.name.value}'"))
          case Some(toolSpec) =>
            approver
              .decide(ApprovalRequest(cmd, call, toolSpec))
              .attempt
              .flatMap {
                case Right(decision) => report(Observation.ApprovalDecided(cmd, call, decision))
                case Left(e) =>
                  report(Observation.ApprovalUnavailable(cmd, call, s"the approver failed: ${e.getMessage}"))
              }
      }

    // ---- teardown ----

    /**
     * Stops every worker and launcher, then the model call and every running tool body, and waits for them. A
     * launcher waiting for a timed-out body to stop is not interrupted; it waits with the teardown. The wait
     * for a cancelled tool has no bound yet; increment 8 adds the grace period and abandonment (ADR-0005).
     */
    private def teardown(workers: List[Fiber[F, Throwable, Unit]]): F[Unit] =
      workers.traverse_(_.cancel) *>
        launchers.get.flatMap(_.values.toList.traverse_(_.cancel)) *>
        modelCall.get.flatMap(_.traverse_(_.cancel)) *>
        runningTools.get.flatMap(_.values.toList.parTraverse_(_.cancel))

  private object Run:
    def create[F[_]](
        agent: Agent[F],
        input: Vector[Message],
        config: RuntimeConfig,
        toolSupervisor: Supervisor[F],
        runSupervisor: Supervisor[F],
        hooks: Hooks[F]
    )(using F: Async[F]): F[Run[F]] =
      for
        inputs <- Queue.bounded[F, Input[F]](config.inputBuffer)
        // Unbounded but small: the machine issues at most one batch at a time, within the tool budget.
        approvalWork <- Queue.unbounded[F, Command.RequestApproval]
        channel <- Channel.bounded[F, RunEvent](config.eventBuffer)
        control <- Deferred[F, Control]
        finished <- Deferred[F, Either[Throwable, RunResult]]
        snapshot <- Ref.of[F, Loop](Loop.initial)
        modelCall <- Ref.of[F, Option[Fiber[F, Throwable, Unit]]](None)
        launchers <- Ref.of[F, Map[CommandId, Fiber[F, Throwable, Unit]]](Map.empty)
        runningTools <- Ref.of[F, Map[CommandId, Fiber[F, Throwable, ToolOutcome]]](Map.empty)
        bodiesActive <- Ref.of[F, Int](0)
        subscribed <- Ref.of[F, Boolean](false)
      yield Run(
        agent,
        input,
        toolSupervisor,
        runSupervisor,
        hooks,
        inputs,
        approvalWork,
        channel,
        control,
        finished,
        snapshot,
        modelCall,
        launchers,
        runningTools,
        bodiesActive,
        subscribed
      )
