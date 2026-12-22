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

import cats.effect.{Async, Ref, Resource, Unique}
import cats.effect.std.{Semaphore, Supervisor}
import cats.syntax.all.*
import fs2.Stream
import sig.machine.*
import sig.model.*

import scala.concurrent.duration.*

/**
 * Runtime settings (ADR-0004, ADR-0005).
 *
 * @param eventBuffer
 *   events waiting for a run's consumer
 * @param inputBuffer
 *   observations waiting for a run's sequencer; a model stream that gets ahead of the run waits here
 * @param cancelGrace
 *   how long Sig waits for a tool body to stop after asking it to (on its timeout, or when its run finishes)
 *   before it stops waiting and records the execution as abandoned. Zero abandons at once.
 * @param maxToolBodies
 *   tool bodies that may be running at once across every run of this runtime, abandoned ones included. A body
 *   holds its permit until it actually terminates, however long after its run that is, so abandoned
 *   operations cannot accumulate without bound: when all permits are held, new tool starts wait.
 */
final case class RuntimeConfig(
    eventBuffer: Int,
    inputBuffer: Int,
    cancelGrace: FiniteDuration = 5.seconds,
    maxToolBodies: Int = 64
) derives CanEqual:

  /** This configuration, or every reason it cannot be used. `SigRuntime.resource` raises the latter. */
  def validated: Either[InvalidRuntimeConfig, RuntimeConfig] =
    val problems = Vector(
      Option.when(eventBuffer < 1 || inputBuffer < 1)(RuntimeConfigProblem.BufferBelowOne),
      Option.when(cancelGrace < Duration.Zero)(RuntimeConfigProblem.NegativeCancelGrace),
      Option.when(maxToolBodies < 1)(RuntimeConfigProblem.NoToolBodies)
    ).flatten
    Either.cond(problems.isEmpty, this, InvalidRuntimeConfig(this, problems))

object RuntimeConfig:
  val default: RuntimeConfig = RuntimeConfig(eventBuffer = 256, inputBuffer = 64)

/** A running agent run. */
trait RunHandle[F[_]]:

  /**
   * The run's events, in the order the machine produced them.
   *
   * Single consumer: the stream may be run once. Running it a second time (also a second `events` call) fails
   * that second stream with `IllegalStateException`; it never splits or duplicates events between consumers.
   * To fan out, consume it once and broadcast (for example with `fs2.concurrent.Topic`).
   *
   * Delivery is best effort: the stream may stop before `RunFinished` if the consumer falls behind when the
   * run is cancelled or times out. The complete record is in `result`.
   */
  def events: Stream[F, RunEvent]

  /**
   * Completes once the run has finished: on success, failure, cancellation, a deadline, or a departed
   * consumer. By then Sig's own resources are released and every tool body has either stopped or been
   * abandoned after the grace period (an uninterruptible tool is waited for). Fails with `InterpreterFailure`
   * only if the interpreter itself failed.
   *
   * A finished run does not mean every external operation has finished: see `state.abandonedRunning`.
   */
  def result: F[RunResult]

  /**
   * Completes once every execution of the run has terminated, abandoned ones included, with the same terminal
   * outcome as `result` and the later terminations and settlements recorded. Has no time bound: an abandoned
   * body may never stop. If the runtime shuts down first, completes with the record as it stands then.
   */
  def settled: F[RunResult]

  /**
   * Asks the run to stop with `Cancelled(Caller)`. Returns at once; `result` reports when it has stopped.
   */
  def cancel: F[Unit]

/**
 * The application-lifetime owner of Sig's shared resources (ADR-0004, ADR-0005).
 *
 * Tool bodies are started as fibers of the runtime's tool supervisor from the beginning, never of a run: a
 * fiber cannot be moved between supervisors, and an abandoned body must stay owned after its run has ended.
 * Releasing the runtime cancels every body still running and waits for each to stop. That wait has no bound:
 * a body that cannot be interrupted delays shutdown until it finishes.
 */
final class SigRuntime[F[_]: Async] private (
    private[runtime] val host: Interpreter.Host[F],
    config: RuntimeConfig
):

  /**
   * Starts a run. The run lives until the resource is released: releasing it while the run is active cancels
   * the run with `Cancelled(ConsumerGone)` and waits for it to finish.
   */
  def start(agent: Agent[F], input: Vector[Message]): Resource[F, RunHandle[F]] =
    startWith(agent, input, Interpreter.Hooks.none)

  private[runtime] def startWith(
      agent: Agent[F],
      input: Vector[Message],
      hooks: Interpreter.Hooks[F]
  ): Resource[F, RunHandle[F]] =
    Interpreter.start(agent, input, config, host, hooks)

  /**
   * The run's events as a stream. Stopping the stream early (for example with `take`) cancels the run. Use
   * `start` to also read the result.
   */
  def run(agent: Agent[F], input: Vector[Message]): Stream[F, RunEvent] =
    Stream.resource(start(agent, input)).flatMap(_.events)

  /** Runs to the end, consuming every event, and returns the result. */
  def runToEnd(agent: Agent[F], input: Vector[Message]): F[RunResult] =
    start(agent, input).use(handle => Async[F].flatMap(handle.events.compile.drain)(_ => handle.result))

  /** Tool bodies running now across all runs, abandoned ones included. At most `config.maxToolBodies`. */
  def activeToolBodies: F[Long] = host.bodyPermits.available.map(config.maxToolBodies - _)

/** One reason a `RuntimeConfig` was refused. */
enum RuntimeConfigProblem derives CanEqual:
  case BufferBelowOne, NegativeCancelGrace, NoToolBodies

  def message: String = this match
    case BufferBelowOne => "eventBuffer and inputBuffer must be at least 1"
    case NegativeCancelGrace => "cancelGrace must not be negative"
    case NoToolBodies => "maxToolBodies must be at least 1"

/** `SigRuntime.resource` refused its configuration. Never empty. */
final case class InvalidRuntimeConfig(config: RuntimeConfig, problems: Vector[RuntimeConfigProblem])
    extends IllegalArgumentException(s"${problems.map(_.message).mkString("; ")}: $config") derives CanEqual

object SigRuntime:
  def resource[F[_]: Async](config: RuntimeConfig = RuntimeConfig.default): Resource[F, SigRuntime[F]] =
    for
      _ <- Resource.eval(Async[F].fromEither(config.validated))
      // Released in reverse: tool bodies first (cancelled, and waited for without a bound), then the keepers
      // (which may record the terminations that caused), then any settlement a keeper did not complete.
      pending <- Resource.make(Ref.of[F, Map[Unique.Token, F[Unit]]](Map.empty))(
        _.get.flatMap(_.values.toList.sequence_)
      )
      keepers <- Supervisor[F](await = false)
      tools <- Supervisor[F](await = false)
      permits <- Resource.eval(Semaphore[F](config.maxToolBodies.toLong))
    yield new SigRuntime(Interpreter.Host(tools, keepers, permits, pending), config)
