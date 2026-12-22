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

package sig.machine

import io.circe.derivation.ConfiguredCodec
import sig.model.*
import sig.model.JsonConfig.given

/**
 * A piece of a streamed model response. Each chunk is its own observation, so the journal keeps the order in
 * which chunks arrived relative to tool completions and cancel or deadline signals (ADR-0007).
 */
enum ModelChunk derives ConfiguredCodec, CanEqual:
  case Text(delta: String)

  /** A complete tool call. Provider adapters assemble streamed argument fragments before emitting it. */
  case ToolCallChunk(call: ToolCall)

/**
 * Why a model call failed. `retryable` is the adapter's judgement (rate limits, overload, transient network).
 */
final case class ModelError(message: String, retryable: Boolean) derives ConfiguredCodec, CanEqual

/** An approver's answer to `Command.RequestApproval`. */
enum ApprovalDecision derives ConfiguredCodec, CanEqual:
  case Approved
  case Denied(reason: String)

/** Who asked for cancellation. */
enum CancelSource derives ConfiguredCodec, CanEqual:
  case Caller, ConsumerGone, RuntimeShutdown

/**
 * A fact from outside the machine. The journal is the ordered sequence of observations; replaying it through
 * [[Machine]] reproduces the run (ADR-0003, ADR-0007).
 */
enum Observation derives ConfiguredCodec, CanEqual:
  /** The run begins with this conversation. */
  case Started(input: Vector[Message])

  case ModelChunkReceived(command: CommandId, chunk: ModelChunk)

  /** The model stream ended normally. `usage` is absent when the provider did not report it. */
  case ModelCompleted(command: CommandId, usage: Option[Usage])

  case ModelFailed(command: CommandId, error: ModelError)

  /**
   * The interpreter is about to run the body of `ExecuteTool(command)`. Journalled before the body starts, so
   * a cancel observed first means the body never ran. An interpreter must not run a body whose start the
   * machine did not accept (ARCHITECTURE.md section 4.4).
   */
  case ToolStarted(command: CommandId)

  /**
   * The interpreter could not prepare the call (its arguments failed to decode or validate), so the body was
   * never started. Valid only for a requested tool that has not started. This is not an execution outcome.
   */
  case ToolPreparationFailed(command: CommandId, reason: String)

  /**
   * The tool's timeout elapsed and the interpreter asked its body to stop. The body may still be running.
   * Valid only for a started tool that is running.
   */
  case ToolTimedOut(command: CommandId)

  /**
   * Sig asked the body to stop and the cancellation grace period elapsed without it stopping, so Sig stopped
   * waiting. Valid for a started tool whose cancellation was requested (by its timeout, or by the run
   * finishing). The body may still be running and keeps its execution slot until a `ToolFinished` reports
   * that it stopped.
   */
  case ToolAbandoned(command: CommandId)

  /**
   * The outcome of executing the tool's body. Valid only for a tool whose start the machine accepted
   * (`ToolStarted`), and afterwards as a late settlement of an unknown outcome.
   */
  case ToolFinished(command: CommandId, outcome: ToolOutcome)

  /**
   * An approver decided on a `RequestApproval`. `call` must be the exact call the request named (id, tool and
   * arguments); a decision about anything else authorizes nothing.
   */
  case ApprovalDecided(command: CommandId, call: ToolCall, decision: ApprovalDecision)

  /**
   * No decision could be obtained for a `RequestApproval`: the approval infrastructure failed. Not a denial
   * by anyone, and recorded as such, but it authorizes nothing: the call does not run. Same matching rules as
   * `ApprovalDecided`.
   */
  case ApprovalUnavailable(command: CommandId, call: ToolCall, reason: String)

  /** The run's wall-time budget elapsed. */
  case DeadlineReached

  case CancelRequested(source: CancelSource)
