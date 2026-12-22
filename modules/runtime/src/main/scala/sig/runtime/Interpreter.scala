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

import cats.effect.{Async, Deferred, Fiber, Outcome as Exit, Poll, Ref, Resource, Unique}
import cats.effect.instances.spawn.parallelForGenSpawn
import cats.effect.std.{Queue, Semaphore, Supervisor}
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
 *
 * Finishing (ARCHITECTURE.md section 5): when the machine finishes the run, the sequencer stops its workers,
 * asks every running body to stop, waits up to `cancelGrace`, records each body as terminated or abandoned,
 * and completes `result`. A keeper fiber, owned by the runtime, then records abandoned bodies as they
 * terminate and completes `settled`.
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

  /**
   * What a run borrows from its runtime: the owners of bodies and keepers, the runtime-wide body limit, and
   * the finalizers that complete `settled` for keepers the runtime's shutdown stops (a fiber cancelled before
   * it starts runs no finalizer of its own: CatsEffectSemanticsSuite).
   */
  final case class Host[F[_]](
      tools: Supervisor[F],
      keepers: Supervisor[F],
      bodyPermits: Semaphore[F],
      pendingSettlements: Ref[F, Map[Unique.Token, F[Unit]]]
  )

  /**
   * A tool body started in the runtime's tool supervisor. `done` is completed by the body's own finalizer, so
   * it is the authoritative record of termination, whoever is waiting.
   */
  private final case class Body[F[_]](
      fiber: Fiber[F, Throwable, ToolOutcome],
      done: Deferred[F, Exit[F, Throwable, ToolOutcome]],
      tool: Tool[F, ?, ?]
  )

  private enum Input[F[_]]:
    case Observed(observation: Observation)

    /** A tool worker asks to start the body of `command`; the reply says whether the machine accepted it. */
    case StartRequest(command: CommandId, reply: Deferred[F, Boolean])

  private enum Control derives CanEqual:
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
      host: Host[F],
      hooks: Hooks[F]
  )(using F: Async[F]): Resource[F, RunHandle[F]] =
    for
      runSupervisor <- Supervisor[F](await = false)
      run <- Resource.eval(Run.create(agent, input, config, host, runSupervisor, hooks))
      _ <- Resource.make(runSupervisor.supervise(run.sequencer))(fiber =>
        run.signal(Control.Cancel(CancelSource.ConsumerGone)) *> fiber.join.void
      )
    yield run.handle

  private final class Run[F[_]](
      agent: Agent[F],
      input: Vector[Message],
      config: RuntimeConfig,
      host: Host[F],
      runSupervisor: Supervisor[F],
      hooks: Hooks[F],
      inputs: Queue[F, Input[F]],
      approvalWork: Queue[F, Command.RequestApproval],
      channel: Channel[F, RunEvent],
      control: Deferred[F, Control],
      finished: Deferred[F, Either[Throwable, RunResult]],
      settledResult: Deferred[F, Either[Throwable, RunResult]],
      snapshot: Ref[F, Loop],
      modelCall: Ref[F, Option[Fiber[F, Throwable, Unit]]],
      launchers: Ref[F, Map[CommandId, Fiber[F, Throwable, Unit]]],
      bodies: Ref[F, Map[CommandId, Body[F]]],
      bodiesAlive: Ref[F, Int],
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
      def settled = settledResult.get.rethrow
      def cancel = signal(Control.Cancel(CancelSource.Caller))

    def signal(c: Control): F[Unit] = control.complete(c).void

    // ---- the sequencer ----

    /**
     * Runs the loop, then concludes the run (uncancelably: its waits are bounded by the grace period, except
     * for uninterruptible tools). Any other exit stops everything and fails the result.
     */
    def sequencer: F[Unit] =
      val body = F.bracketCase(startWorkers)(workers =>
        loop(Loop.initial, Some(Observation.Started(input))).flatMap(l =>
          F.uncancelable(_ => conclude(workers, l))
        )
      ) { (workers, exit) =>
        exit match
          case Exit.Succeeded(_) => F.unit
          case Exit.Errored(e) => abandonAll(workers) *> fail(e)
          case Exit.Canceled() =>
            abandonAll(workers) *> fail(IllegalStateException("the run was cancelled from outside"))
      }
      body.void.guarantee(fail(IllegalStateException("the run ended without a result")))

    private def fail(cause: Throwable): F[Unit] =
      snapshot.get.flatMap { l =>
        val unresolved = InterpreterFailure.unresolvedIn(spec, l.state)
        val failure = Left(InterpreterFailure(l.trace, l.journal, unresolved, cause))
        // Only if this failure is the run's result: after a successful conclusion `settled` belongs to the
        // keeper, which may still be waiting for abandoned bodies.
        finished.complete(failure).flatMap(won => settledResult.complete(failure).void.whenA(won))
      }

    /**
     * `first` is accepted before reading any input (the `Started` observation). The loop ends when the
     * machine finishes the run; a crash on the control path raises.
     */
    private def loop(current: Loop, first: Option[Observation]): F[Loop] =
      if current.state.isFinished then F.pure(current)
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
     * Journal, transition, dispatch, publish. The only place the state changes while the run is active. The
     * snapshot is updated before any command is dispatched, so an interpreter failure from here on still sees
     * this observation (and so every tool start it accepted).
     */
    private def accept(current: Loop, obs: Observation): F[Loop] =
      for
        recorded <- record(current, obs)
        t = recorded.lastTransition
        _ <- t.commands.traverse_(dispatch)
        delivering <- publish(t.events, current.delivering)
        next = recorded.loop.copy(delivering = delivering)
        _ <- snapshot.set(next)
      yield next

    private final case class Recorded(loop: Loop, lastTransition: Transition)

    /** Journals `obs` and applies the transition, without dispatching or publishing anything. */
    private def record(current: Loop, obs: Observation): F[Recorded] =
      F.realTime.flatMap { now =>
        val t = Machine.transition(spec, current.state, obs)
        val entry = JournalEntry(current.sequence + 1, now.toMillis, obs)
        val next = Loop(
          t.state,
          entry.sequence,
          current.journal :+ entry,
          current.commands ++ t.commands,
          current.events ++ t.events,
          current.delivering
        )
        snapshot.set(next).as(Recorded(next, t))
      }

    /** After the finish: the machine issues no commands or events, so recording is all there is to do. */
    private def recordAfterFinish(current: Loop, obs: Observation): F[Loop] = record(current, obs).map(_.loop)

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
     * and `conclude` stops everything still in flight.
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
     * `maxConcurrentTools` executions occupying slots (abandoned ones included), and frees a slot only when
     * the body has stopped.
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
     * Takes a runtime body permit, then the start handshake (ARCHITECTURE.md section 4.4), then the body. The
     * permit is released by whoever ends up responsible for it: this launcher if the body never starts, the
     * body's own finalizer otherwise, so it is held exactly while a body may be running.
     */
    private def startThenRun(cmd: CommandId, tool: Tool[F, ?, ?], body: F[ToolOutcome]): F[Unit] =
      val release = host.bodyPermits.release
      F.uncancelable { poll =>
        poll(host.bodyPermits.acquire) *> Deferred[F, Boolean].flatMap { reply =>
          val handshake =
            hook(hooks.beforeStartRequest(cmd)) *> inputs.offer(Input.StartRequest(cmd, reply)) *> reply.get
          poll(handshake).onError(_ => release).onCancel(release).flatMap {
            case false => release // the run finished first: the body never runs
            case true =>
              // From here the machine counts the tool as started. A cancel landing before the body is
              // supervised (here, or in the hook) leaves a tool counted as started that never ran: an
              // over-approximation, never the reverse.
              poll(hook(hooks.beforeBody(cmd))).onError(_ => release).onCancel(release) *>
                startBody(cmd, tool, body, release).flatMap(b => awaitBody(cmd, b, poll))
          }
        }
      }

    /**
     * Starts the body in the runtime's tool supervisor; its finalizer records termination and frees the
     * permit.
     */
    private def startBody(
        cmd: CommandId,
        tool: Tool[F, ?, ?],
        body: F[ToolOutcome],
        release: F[Unit]
    ): F[Body[F]] =
      val start =
        for
          done <- Deferred[F, Exit[F, Throwable, ToolOutcome]]
          _ <- enterBody
          wrapped = body.guaranteeCase(exit => done.complete(exit) *> bodiesAlive.update(_ - 1) *> release)
          fiber <- host.tools.supervise(wrapped)
          b = Body(fiber, done, tool)
          _ <- bodies.update(_ + (cmd -> b))
        yield b
      start.onError(_ => release)

    /** Defensive check of the machine's bound: more bodies alive than allowed is an interpreter failure. */
    private def enterBody: F[Unit] =
      bodiesAlive.updateAndGet(_ + 1).flatMap { n =>
        F.raiseError(
          IllegalStateException(s"$n tool bodies running; the limit is ${spec.budget.maxConcurrentTools}")
        ).whenA(n > spec.budget.maxConcurrentTools)
      }

    /**
     * Waits for the body, bounded by its timeout. On a timeout: report it, ask the body to stop, and wait up
     * to the grace period. If it stops, report its outcome. If not, report it abandoned and keep waiting, so
     * that its termination (which frees its slot) is reported when it happens.
     */
    private def awaitBody(cmd: CommandId, b: Body[F], poll: Poll[F]): F[Unit] =
      def finishWith(exit: Exit[F, Throwable, ToolOutcome], reason: Option[UnknownReason]) =
        outcomeOf(b.tool, exit, reason).flatMap(o => poll(report(Observation.ToolFinished(cmd, o))))
      b.tool.timeout match
        case None => poll(b.done.get).flatMap(finishWith(_, None))
        case Some(limit) =>
          poll(F.race(b.done.get, F.sleep(limit))).flatMap {
            case Left(exit) => finishWith(exit, None)
            case Right(_) =>
              val timedOut = Some(UnknownReason.TimedOut)
              poll(report(Observation.ToolTimedOut(cmd))) *> requestCancel(b) *>
                poll(F.race(b.done.get, F.sleep(config.cancelGrace))).flatMap {
                  case Left(exit) => finishWith(exit, timedOut)
                  case Right(_) =>
                    poll(report(Observation.ToolAbandoned(cmd))) *>
                      poll(b.done.get).flatMap(finishWith(_, timedOut))
                }
          }

    /**
     * Asks the body to stop without waiting: `fiber.cancel` waits for termination and cannot be interrupted,
     * so it runs in its own fiber, owned by the runtime like the body (CatsEffectSemanticsSuite).
     */
    private def requestCancel(b: Body[F]): F[Unit] = host.tools.supervise(b.fiber.cancel).void

    private def outcomeOf(
        tool: Tool[F, ?, ?],
        exit: Exit[F, Throwable, ToolOutcome],
        cancelledFor: Option[UnknownReason]
    ): F[ToolOutcome] =
      exit match
        case Exit.Succeeded(outcome) => outcome
        case Exit.Errored(e) =>
          F.pure(tool.spec.effect match
            case ToolEffect.ReadOnly =>
              ToolOutcome.Failed(s"tool '${tool.name.value}' failed: ${e.getMessage}")
            case ToolEffect.SideEffecting => ToolOutcome.Unknown(UnknownReason.FailedDuringExecution))
        // Cancelled by Sig for this reason; otherwise only the runtime's shutdown cancels a body.
        case Exit.Canceled() =>
          F.pure(ToolOutcome.Unknown(cancelledFor.getOrElse(UnknownReason.AbortedInFlight)))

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

    // ---- finishing ----

    /** Stops the approval worker, the timer, every launcher and the model call, and waits for them. */
    private def stopWorkers(workers: List[Fiber[F, Throwable, Unit]]): F[Unit] =
      workers.traverse_(_.cancel) *>
        launchers.get.flatMap(_.values.toList.traverse_(_.cancel)) *>
        modelCall.get.flatMap(_.traverse_(_.cancel))

    /**
     * The run has finished. Stop the workers; record what they had already reported; ask every running body
     * to stop and wait up to the grace period; record each as terminated or abandoned; complete `result`.
     * Then hand any abandoned bodies to a keeper, which completes `settled` when they have all terminated.
     */
    private def conclude(workers: List[Fiber[F, Throwable, Unit]], finishedLoop: Loop): F[Unit] =
      for
        _ <- stopWorkers(workers)
        _ <- channel.close
        drained <- drainInputs(finishedLoop)
        concluded <- stopBodies(drained)
        result <- resultOf(concluded)
        _ <- finished.complete(Right(result))
        _ <-
          if concluded.state.abandonedRunning.isEmpty then settledResult.complete(Right(result)).void
          else
            // Registered before the keeper exists, so the runtime completes `settled` even if it stops the
            // keeper before it ever runs; the keeper withdraws it once it has completed `settled` itself.
            F.unique.flatMap { token =>
              host.pendingSettlements.update(_ + (token -> settleAtShutdown)) *>
                host.keepers.supervise(keep(concluded) *> host.pendingSettlements.update(_ - token)).void
            }
      yield ()

    /** The run's result; only reached once the machine has finished the run, so failing here is a bug. */
    private def resultOf(l: Loop): F[RunResult] =
      F.fromOption(
        RunResult.finished(l.trace, l.journal),
        IllegalStateException("the run has no outcome yet")
      )

    /** Observations already queued when the run finished; start requests in the queue are refused. */
    private def drainInputs(current: Loop): F[Loop] =
      inputs
        .tryTakeN(None)
        .flatMap(_.foldLeftM(current) {
          case (l, Input.Observed(obs)) => recordAfterFinish(l, obs)
          case (l, Input.StartRequest(_, reply)) => reply.complete(false).as(l)
        })

    /**
     * Every execution the machine has not seen terminate and has not abandoned: ask a cooperative body to
     * stop (unless its timeout already did), wait for an uninterruptible one without a bound, and wait for a
     * cooperative one up to `cancelGrace`. Records each, in the order they resolved, as terminated or
     * abandoned.
     */
    private def stopBodies(current: Loop): F[Loop] =
      bodies.get.flatMap { running =>
        val pending = current.state.unterminated.filterNot(_.isAbandoned)
        val resolve: Execution => F[Observation] = e =>
          val reason = reasonOf(e.status)
          running.get(e.command) match
            // Accepted as started, but its launcher was stopped before the body was supervised: it never ran.
            case None => F.pure(Observation.ToolFinished(e.command, ToolOutcome.Unknown(reason)))
            case Some(b) =>
              val outcome = (exit: Exit[F, Throwable, ToolOutcome]) =>
                outcomeOf(b.tool, exit, Some(reason)).map(Observation.ToolFinished(e.command, _))
              b.tool.spec.cancellation match
                case CancellationMode.Uninterruptible => b.done.get.flatMap(outcome)
                case CancellationMode.Cooperative =>
                  val ask = if e.status == ExecutionStatus.CancelRequested(UnknownReason.TimedOut) then F.unit
                  else requestCancel(b)
                  ask *> F.race(b.done.get, F.sleep(config.cancelGrace)).flatMap {
                    case Left(exit) => outcome(exit)
                    case Right(_) => F.pure(Observation.ToolAbandoned(e.command))
                  }
        Stream
          .emits(pending)
          .map(e => Stream.eval(resolve(e)))
          .parJoinUnbounded
          .evalScan(current)(recordAfterFinish)
          .compile
          .lastOrError
      }

    private def reasonOf(status: ExecutionStatus): UnknownReason = status match
      case ExecutionStatus.CancelRequested(r) => r
      case ExecutionStatus.Abandoned(r) => r
      case _ => UnknownReason.AbortedInFlight

    /**
     * Owned by the runtime, after the run's own fibers are gone: the single holder of the finished record
     * from here on. Records each abandoned body's termination as it happens (frozen outcome; accounting
     * only), then completes `settled`. If the runtime shuts down first, completes `settled` with the record
     * so far.
     */
    private def keep(current: Loop): F[Unit] =
      bodies.get.flatMap { running =>
        val waitFor: Execution => F[Observation] = e =>
          running.get(e.command) match
            case Some(b) => b.done.get.flatMap(terminationOf(b, e, _))
            case None => F.pure(Observation.ToolFinished(e.command, ToolOutcome.Unknown(reasonOf(e.status))))
        Stream
          .emits(current.state.abandonedRunning)
          .map(e => Stream.eval(waitFor(e)))
          .parJoinUnbounded
          .evalScan(current)(recordAfterFinish)
          .compile
          .lastOrError
          .flatMap(l => resultOf(l).flatMap(r => settledResult.complete(Right(r)).void))
      }

    private def terminationOf(
        b: Body[F],
        e: Execution,
        exit: Exit[F, Throwable, ToolOutcome]
    ): F[Observation] =
      outcomeOf(b.tool, exit, Some(reasonOf(e.status))).map(Observation.ToolFinished(e.command, _))

    /**
     * Run by the runtime during shutdown, after every body and keeper has stopped, so it is the only writer
     * left: records each abandoned body that has terminated (the shutdown may have just let one finish), then
     * completes `settled` with the record as it stands. Does nothing if the keeper got there first.
     */
    private def settleAtShutdown: F[Unit] =
      settledResult.tryGet.flatMap {
        case Some(_) => F.unit
        case None =>
          (snapshot.get, bodies.get).flatMapN { (l, running) =>
            l.state.abandonedRunning
              .traverseFilter(e =>
                running
                  .get(e.command)
                  .flatTraverse(b => b.done.tryGet.flatMap(_.traverse(terminationOf(b, e, _))))
              )
              .flatMap(_.foldLeftM(l)(recordAfterFinish))
              .flatMap(done => resultOf(done).flatMap(r => settledResult.complete(Right(r)).void))
          }
      }

    /**
     * The interpreter failed: stop the workers, ask every body to stop, and wait up to the grace period. What
     * did not stop is reported in `InterpreterFailure.unresolved`; nothing is recorded as an outcome.
     */
    private def abandonAll(workers: List[Fiber[F, Throwable, Unit]]): F[Unit] =
      stopWorkers(workers) *> channel.close *> bodies.get.flatMap(_.values.toList.parTraverse_ { b =>
        b.done.tryGet.flatMap {
          case Some(_) => F.unit
          case None => requestCancel(b) *> F.race(b.done.get, F.sleep(config.cancelGrace)).void
        }
      })

  private object Run:
    def create[F[_]](
        agent: Agent[F],
        input: Vector[Message],
        config: RuntimeConfig,
        host: Host[F],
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
        settled <- Deferred[F, Either[Throwable, RunResult]]
        snapshot <- Ref.of[F, Loop](Loop.initial)
        modelCall <- Ref.of[F, Option[Fiber[F, Throwable, Unit]]](None)
        launchers <- Ref.of[F, Map[CommandId, Fiber[F, Throwable, Unit]]](Map.empty)
        bodies <- Ref.of[F, Map[CommandId, Body[F]]](Map.empty)
        bodiesAlive <- Ref.of[F, Int](0)
        subscribed <- Ref.of[F, Boolean](false)
      yield Run(
        agent,
        input,
        config,
        host,
        runSupervisor,
        hooks,
        inputs,
        approvalWork,
        channel,
        control,
        finished,
        settled,
        snapshot,
        modelCall,
        launchers,
        bodies,
        bodiesAlive,
        subscribed
      )
