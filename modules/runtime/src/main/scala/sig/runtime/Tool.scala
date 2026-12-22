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

import cats.MonadThrow
import cats.syntax.all.*
import io.circe.{Decoder, DecodingFailure, Encoder, Json}
import scala.concurrent.duration.FiniteDuration
import sig.model.*

/**
 * Raised by a tool body for a known, clean failure: the tool did not apply any effect. It becomes
 * `ToolOutcome.Failed(message)` and the model sees the message.
 *
 * Any other exception from a side-effecting tool becomes `Unknown(FailedDuringExecution)`, because the effect
 * may have been applied part-way through (ADR-0015). Raise `ToolError` only when you know it was not.
 */
final class ToolError(message: String) extends RuntimeException(message, null, false, false)

/**
 * A typed tool (ADR-0013): the static `ToolSpec` the machine and the model see, a decoder and semantic
 * validation for the model's arguments, an encoder for the result, and the body.
 *
 * Model output is untrusted. Arguments are decoded and validated before the body can run: a malformed or
 * invalid argument becomes an error result for the model, and the body never sees it.
 *
 * Resources: a tool that needs a long-lived resource (a client, a pool) should be constructed from it, inside
 * a `Resource` that outlives the runs using the tool. Per-call resources belong inside the body
 * (`Resource.use`), so they are released when the call ends or is cancelled.
 */
final case class Tool[F[_], In, Out] private (
    spec: ToolSpec,
    decoder: Decoder[In],
    encoder: Encoder[Out],
    validate: In => Either[String, Unit],
    body: In => F[Out],
    timeout: Option[FiniteDuration] = None
):
  def name: ToolName = spec.name

  /**
   * Bounds one execution. When it elapses the interpreter cancels the body and waits for it to stop; the
   * execution slot stays held until it has. If the body was cancelled, the outcome is `Unknown(TimedOut)`:
   * the effect may or may not have happened, and it is never retried. If the body finished anyway (it was in
   * an uncancelable region), its real outcome is reported. Must be positive; `Agent.of` checks it.
   */
  def withTimeout(limit: FiniteDuration): Tool[F, In, Out] = copy(timeout = Some(limit))

  /**
   * Adds a semantic check on decoded arguments, for rules a decoder cannot express (ranges, cross-field
   * rules).
   */
  def validated(check: In => Either[String, Unit]): Tool[F, In, Out] =
    copy(validate = in => validate(in).flatMap(_ => check(in)))

  def withPolicy(policy: ToolPolicy): Tool[F, In, Out] = copy(spec = spec.copy(policy = policy))

  def withCancellation(mode: CancellationMode): Tool[F, In, Out] = copy(spec = spec.copy(cancellation = mode))

  /** Only read-only tools may report an unknown outcome to the model; `AgentSpec.of` enforces it. */
  def withOnUnknown(policy: UnknownOutcomePolicy): Tool[F, In, Out] =
    copy(spec = spec.copy(onUnknown = policy))

  /**
   * Decodes and validates `arguments` without running anything. `Left` is the error result for the model;
   * `Right` is the body, ready to run, with its result already mapped to a `ToolOutcome`.
   *
   * The interpreter uses the split to tell "the tool was asked for" from "the tool's body actually started".
   */
  def prepare(arguments: Json)(using F: MonadThrow[F]): Either[String, F[ToolOutcome]] =
    def invalid(detail: String) = s"invalid arguments for tool '${name.value}': $detail"
    for
      in <- Either
        .catchNonFatal(decoder.decodeJson(arguments))
        .leftMap(e => DecodingFailure(e.getMessage, Nil))
        .flatten
        .leftMap(e => invalid(e.getMessage))
      _ <- validate(in).leftMap(invalid)
    yield F.catchNonFatal(body(in)).flatten.attempt.map {
      case Right(out) => ToolOutcome.Succeeded(encoder(out))
      case Left(known: ToolError) => ToolOutcome.Failed(known.getMessage)
      case Left(other) =>
        spec.effect match
          case ToolEffect.ReadOnly =>
            ToolOutcome.Failed(
              s"tool '${name.value}' failed: ${other.getClass.getSimpleName}: ${other.getMessage}"
            )
          case ToolEffect.SideEffecting => ToolOutcome.Unknown(UnknownReason.FailedDuringExecution)
    }

  /** Decodes, validates and runs. A decode or validation failure is `Failed` and the body never runs. */
  def execute(arguments: Json)(using F: MonadThrow[F]): F[ToolOutcome] =
    prepare(arguments).fold(message => F.pure(ToolOutcome.Failed(message)), identity)

object Tool:

  /**
   * A tool that changes nothing outside the run. Runs automatically; an unknown outcome is reported to the
   * model.
   */
  def readOnly[F[_], In: Decoder, Out: Encoder](name: String, description: String, inputSchema: Json)(
      body: In => F[Out]
  ): Tool[F, In, Out] =
    Tool(
      ToolSpec.readOnly(ToolName(name), description, inputSchema),
      Decoder[In],
      Encoder[Out],
      noCheck,
      body
    )

  /**
   * A tool with external effects. Requires approval; an unknown outcome halts the run (ADR-0013, ADR-0015).
   */
  def sideEffecting[F[_], In: Decoder, Out: Encoder](name: String, description: String, inputSchema: Json)(
      body: In => F[Out]
  ): Tool[F, In, Out] =
    Tool(
      ToolSpec.sideEffecting(ToolName(name), description, inputSchema),
      Decoder[In],
      Encoder[Out],
      noCheck,
      body
    )

  private def noCheck[In]: In => Either[String, Unit] = _ => Right(())
