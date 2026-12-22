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

import cats.effect.{Async, Resource}
import cats.effect.std.Supervisor
import cats.syntax.all.*
import fs2.Stream
import sig.machine.*
import sig.model.*

/**
 * Sizes of a run's buffers. Both are bounded, so a slow consumer slows the run instead of growing memory
 * (ADR-0004).
 *
 * @param eventBuffer
 *   events waiting for the consumer
 * @param inputBuffer
 *   observations waiting for the sequencer; a model stream that gets ahead of the run waits here
 */
final case class RuntimeConfig(eventBuffer: Int, inputBuffer: Int)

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
   * Completes once the run has finished and its resources are released: on success, failure, cancellation, a
   * deadline, or a departed consumer. Fails with `InterpreterFailure` only if the interpreter itself failed.
   */
  def result: F[RunResult]

  /**
   * Asks the run to stop with `Cancelled(Caller)`. Returns at once; `result` reports when it has stopped.
   */
  def cancel: F[Unit]

/**
 * The application-lifetime owner of Sig's shared resources (ADR-0004). Tool bodies run as fibers of its
 * supervisor, not of the run, so that (from increment 8) a run can stop waiting for a tool that does not stop
 * when cancelled while the fiber stays owned. Releasing the runtime cancels any tool still running.
 */
final class SigRuntime[F[_]: Async] private (toolSupervisor: Supervisor[F], config: RuntimeConfig):

  /**
   * Starts a run. The run lives until the resource is released: releasing it while the run is active cancels
   * the run with `Cancelled(ConsumerGone)` and waits for it to finish.
   */
  def start(agent: Agent[F], input: Vector[Message]): Resource[F, RunHandle[F]] =
    Interpreter.start(agent, input, config, toolSupervisor, Interpreter.Hooks.none)

  /**
   * The run's events as a stream. Stopping the stream early (for example with `take`) cancels the run. Use
   * `start` to also read the result.
   */
  def run(agent: Agent[F], input: Vector[Message]): Stream[F, RunEvent] =
    Stream.resource(start(agent, input)).flatMap(_.events)

  /** Runs to the end, consuming every event, and returns the result. */
  def runToEnd(agent: Agent[F], input: Vector[Message]): F[RunResult] =
    start(agent, input).use(handle => Async[F].flatMap(handle.events.compile.drain)(_ => handle.result))

object SigRuntime:
  def resource[F[_]: Async](config: RuntimeConfig = RuntimeConfig.default): Resource[F, SigRuntime[F]] =
    val invalid = config.eventBuffer < 1 || config.inputBuffer < 1
    Resource.eval(
      if invalid then
        Async[F].raiseError[Unit](IllegalArgumentException(s"buffers must be at least 1: $config"))
      else Async[F].unit
    ) *> Supervisor[F](await = false).map(new SigRuntime(_, config))
