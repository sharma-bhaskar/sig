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

import fs2.Stream
import sig.machine.*
import sig.model.*

/** What the machine asks a model for: the request and the output cap from `Command.CallModel`. */
final case class ModelCall(request: ModelRequest, maxOutputTokens: Option[Int]) derives CanEqual

/** One element of a model's streamed response. */
enum ModelStreamEvent derives CanEqual:
  case Chunk(chunk: ModelChunk)

  /** The response ended normally. `usage` is absent when the provider did not report it. */
  case Completed(usage: Option[Usage])

/**
 * A failure the provider understands, raised in the stream. `error.retryable` is the provider's judgement
 * (rate limits, overload, transient network). Any other exception is treated as a non-retryable failure.
 */
final class ModelCallException(val error: ModelError)
    extends RuntimeException(error.message, null, false, false)

/**
 * The provider SPI (ADR-0009, ADR-0010): one model call as a stream.
 *
 * Contract:
 *   - Emit chunks, then exactly one `Completed`. Anything after `Completed` is ignored.
 *   - Acquire everything the call needs inside the stream (`Stream.resource`, `Stream.bracket`), so that
 *     cancelling or dropping the stream releases it. Long-lived resources (an HTTP client pool) belong to
 *     whoever constructed the model, typically as a `Resource[F, ChatModel[F]]`.
 *   - Report known failures as `ModelCallException`. Do not retry inside the stream: retries are the
 *     machine's decision and count against the run's budget (ADR-0006).
 */
trait ChatModel[F[_]]:
  def stream(call: ModelCall): Stream[F, ModelStreamEvent]

/** Turns one `CallModel` command into the observations the machine expects, in the order they arrive. */
object ModelObservations:

  /** The error reported when a stream ends without `Completed`. Truncation is usually transient. */
  val truncated: ModelError =
    ModelError("the model stream ended before the response was complete", retryable = true)

  /**
   * Each chunk becomes `ModelChunkReceived`; the stream ends with exactly one `ModelCompleted` or
   * `ModelFailed`. Errors raised by the provider become `ModelFailed`; cancellation is not an error and
   * simply stops the stream.
   */
  def of[F[_]](model: ChatModel[F], command: Command.CallModel): Stream[F, Observation] =
    val id = command.id
    // suspend: a provider that throws while building its stream is reported like one that fails in it.
    val observations = Stream
      .suspend(model.stream(ModelCall(command.request, command.maxOutputTokens)))
      .map {
        case ModelStreamEvent.Chunk(chunk) => Observation.ModelChunkReceived(id, chunk)
        case ModelStreamEvent.Completed(usage) => Observation.ModelCompleted(id, usage)
      }
      .takeThrough(!isCompletion(_))
    (observations.map(Some(_)) ++ Stream.emit(None)).zipWithPrevious
      .flatMap {
        case (_, Some(obs)) => Stream.emit(obs)
        case (previous, None) =>
          if previous.flatten.exists(isCompletion) then Stream.empty
          else Stream.emit(Observation.ModelFailed(id, truncated))
      }
      .handleErrorWith(e => Stream.emit(Observation.ModelFailed(id, toModelError(e))))

  def toModelError(e: Throwable): ModelError = e match
    case known: ModelCallException => known.error
    case other => ModelError(s"unexpected ${other.getClass.getName}: ${other.getMessage}", retryable = false)

  private def isCompletion(obs: Observation): Boolean = obs match
    case _: Observation.ModelCompleted => true
    case _ => false
