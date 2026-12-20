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

import cats.effect.{Async, Deferred, Fiber, Outcome as Exit, Ref, Resource}
import cats.effect.std.{Queue, Supervisor}
import cats.effect.syntax.all.*
import cats.syntax.all.*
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
 *   - **Workers** (one fiber each): the model call, a tool worker that runs tools one at a time in command
 *     order, an approval worker, and the deadline timer. Workers never touch the state; they send
 *     observations to the sequencer through a bounded queue.
 *   - **Control path**: cancel, deadline and interpreter errors complete a `Deferred` that the sequencer
 *     races against its queue and against event publishing, so termination never waits for queue or channel
 *     space.
 *
 * A tool body starts only after the sequencer has accepted its `ToolStarted` observation. A cancel accepted
 * first means the body never runs, and the machine knows it.
 */
private[runtime] object Interpreter:

  /** Test-only fault injection. */
  final case class Hooks[F[_]](beforeDispatch: Command => Option[F[Unit]])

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
      toolWork: Queue[F, Command.ExecuteTool],
      approvalWork: Queue[F, Command.RequestApproval],
      channel: Channel[F, RunEvent],
      control: Deferred[F, Control],
      finished: Deferred[F, Either[Throwable, RunResult]],
      snapshot: Ref[F, Loop],
      modelCall: Ref[F, Option[Fiber[F, Throwable, Unit]]],
      runningTool: Ref[F, Option[Fiber[F, Throwable, ToolOutcome]]]
  )(using F: Async[F]):
    private val spec = agent.spec
    private val approver = Approver.guarded(agent.approver)

    val handle: RunHandle[F] = new RunHandle[F]:
      def events = channel.stream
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
      snapshot.get.flatMap(l => finished.complete(Left(InterpreterFailure(l.trace, l.journal, cause))).void)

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

    /** Journal, transition, dispatch, publish. The only place the state changes. */
    private def accept(current: Loop, obs: Observation): F[Loop] =
      for
        now <- F.realTime
        t = Machine.transition(spec, current.state, obs)
        entry = JournalEntry(current.sequence + 1, now.toMillis, obs)
        _ <- t.commands.traverse_(dispatch)
        delivering <- publish(t.events, current.delivering)
        next = Loop(
          t.state,
          entry.sequence,
          current.journal :+ entry,
          current.commands ++ t.commands,
          current.events ++ t.events,
          delivering
        )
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
        case c: Command.ExecuteTool => toolWork.offer(c)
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
        toolWorker.foreverM[Unit],
        approvalWorker.foreverM[Unit],
        F.sleep(spec.budget.deadline) *> signal(Control.Deadline)
      ).traverse(w => runSupervisor.supervise(crashOnError(w)))

    private def crashOnError(work: F[Unit]): F[Unit] = work.handleErrorWith(e => signal(Control.Crash(e)))

    private def report(obs: Observation): F[Unit] = inputs.offer(Input.Observed(obs))

    /** Runs tools one at a time, in the order their commands were issued. */
    private def toolWorker: F[Unit] =
      toolWork.take.flatMap { case Command.ExecuteTool(cmd, call) =>
        agent.tools.get(call.name) match
          case None =>
            report(
              Observation.ToolFinished(cmd, ToolOutcome.Failed(s"no implementation for '${call.name.value}'"))
            )
          case Some(tool) =>
            tool.prepare(call.arguments) match
              // Decoding or validation failed: the body never runs, so there is no start to confirm.
              case Left(message) => report(Observation.ToolFinished(cmd, ToolOutcome.Failed(message)))
              case Right(body) => startThenRun(cmd, tool, body)
      }

    private def startThenRun(cmd: CommandId, tool: Tool[F, ?, ?], body: F[ToolOutcome]): F[Unit] =
      Deferred[F, Boolean].flatMap { reply =>
        inputs.offer(Input.StartRequest(cmd, reply)) *> reply.get.flatMap {
          case false => F.unit // the run finished first: the body never runs
          case true =>
            F.uncancelable { poll =>
              toolSupervisor
                .supervise(body)
                .flatTap(fiber => runningTool.set(Some(fiber)))
                .flatMap(fiber => poll(fiber.join))
            }.flatMap(exit => runningTool.set(None) *> outcomeOf(tool, exit))
              .flatMap(outcome => report(Observation.ToolFinished(cmd, outcome)))
        }
      }

    private def outcomeOf(tool: Tool[F, ?, ?], exit: Exit[F, Throwable, ToolOutcome]): F[ToolOutcome] =
      exit match
        case Exit.Succeeded(outcome) => outcome
        case Exit.Errored(e) =>
          F.pure(tool.spec.effect match
            case ToolEffect.ReadOnly =>
              ToolOutcome.Failed(s"tool '${tool.name.value}' failed: ${e.getMessage}")
            case ToolEffect.SideEffecting => ToolOutcome.Unknown(UnknownReason.FailedDuringExecution))
        // Only the runtime's shutdown cancels a tool while its run is still active.
        case Exit.Canceled() => F.pure(ToolOutcome.Unknown(UnknownReason.AbortedInFlight))

    /** Asks the approver, one request at a time. A failing approver is a denial. */
    private def approvalWorker: F[Unit] =
      approvalWork.take.flatMap { case Command.RequestApproval(cmd, call) =>
        spec.tool(call.name) match
          case None =>
            report(Observation.ApprovalDecided(cmd, call, ApprovalDecision.Denied("unknown tool")))
          case Some(toolSpec) =>
            approver
              .decide(ApprovalRequest(cmd, call, toolSpec))
              .handleError(e => ApprovalDecision.Denied(s"the approver failed: ${e.getMessage}"))
              .flatMap(decision => report(Observation.ApprovalDecided(cmd, call, decision)))
      }

    // ---- teardown ----

    /**
     * Stops every worker, then the model call and the running tool, and waits for them. Increment 6 waits for
     * a cancelled tool without a bound; increment 8 adds the grace period and abandonment (ADR-0005).
     */
    private def teardown(workers: List[Fiber[F, Throwable, Unit]]): F[Unit] =
      workers.traverse_(_.cancel) *>
        modelCall.get.flatMap(_.traverse_(_.cancel)) *>
        runningTool.get.flatMap(_.traverse_(_.cancel))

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
        toolWork <- Queue.unbounded[F, Command.ExecuteTool]
        approvalWork <- Queue.unbounded[F, Command.RequestApproval]
        channel <- Channel.bounded[F, RunEvent](config.eventBuffer)
        control <- Deferred[F, Control]
        finished <- Deferred[F, Either[Throwable, RunResult]]
        snapshot <- Ref.of[F, Loop](Loop.initial)
        modelCall <- Ref.of[F, Option[Fiber[F, Throwable, Unit]]](None)
        runningTool <- Ref.of[F, Option[Fiber[F, Throwable, ToolOutcome]]](None)
      yield Run(
        agent,
        input,
        toolSupervisor,
        runSupervisor,
        hooks,
        inputs,
        toolWork,
        approvalWork,
        channel,
        control,
        finished,
        snapshot,
        modelCall,
        runningTool
      )
