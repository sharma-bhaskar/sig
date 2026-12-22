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
 * A public notification about a run, for UIs, tracing and tests. Produced only by the transition function.
 *
 * Delivery to a consumer is best effort (ADR-0016); the run's outcome is authoritative in its result, not in
 * whether [[RunEvent.RunFinished]] was received.
 */
enum RunEvent derives ConfiguredCodec, CanEqual:
  case RunStarted(messages: Int)

  /** The machine issued `CallModel`. `step` counts model turns from 1; `attempt` counts retries from 1. */
  case ModelCallRequested(command: CommandId, step: Int, attempt: Int)

  case TextDelta(command: CommandId, text: String)
  case ToolCallReceived(command: CommandId, call: ToolCall)
  case ModelCallCompleted(command: CommandId, usage: UsageReport)

  /** `retrying` is true when this same transition issued the retry. */
  case ModelCallFailed(command: CommandId, error: ModelError, retrying: Boolean)

  /**
   * The model's reply could not be used safely, so none of it entered the transcript and none of its tool
   * calls ran. Counts as a failed attempt. `retrying` is true when this same transition issued the retry.
   */
  case ModelReplyRejected(command: CommandId, reason: String, retrying: Boolean)

  /** The model asked for a tool the spec does not declare. It was not run; the model gets an error result. */
  case ToolCallRejected(call: ToolCall, reason: String)

  /** The machine asked an approver about this call. */
  case ApprovalRequested(command: CommandId, call: ToolCall)

  /** The approver approved the call; `ExecuteTool` follows in the same transition. */
  case ApprovalGranted(command: CommandId, call: ToolCall)

  /** The call was denied, by its policy or by the approver, and will never run. */
  case ToolDenied(call: ToolCall, reason: String)

  /** No approval decision could be obtained for the call; it will never run. Not a denial. */
  case ApprovalUnavailable(command: CommandId, call: ToolCall, reason: String)

  /**
   * An approval decision was not applied: it named no pending request, a request already decided, or a call
   * other than the one requested. It authorizes nothing and changes nothing.
   */
  case ApprovalIgnored(command: CommandId, reason: String)

  /** The machine issued `ExecuteTool`. The tool has been requested, not necessarily started. */
  case ToolExecutionRequested(command: CommandId, call: ToolCall)

  /** The tool's arguments failed to decode or validate; its body never ran. */
  case ToolPreparationFailed(command: CommandId, call: ToolCall, reason: String)

  /** The interpreter confirmed that the tool's body is starting: from here, its effect may happen. */
  case ToolExecutionStarted(command: CommandId, call: ToolCall)

  case ToolFinished(command: CommandId, call: ToolCall, outcome: ToolOutcome)

  /** The tool's timeout elapsed; Sig asked its body to stop. It may still be running. */
  case ToolCancellationRequested(command: CommandId, call: ToolCall, reason: UnknownReason)

  /**
   * The body did not stop within the grace period; Sig stopped waiting. The call's outcome is unknown, and
   * the body may still be running: it keeps its execution slot.
   */
  case ToolAbandoned(command: CommandId, call: ToolCall)

  /**
   * A tool Sig had stopped waiting for has stopped, which frees its slot. A known outcome is also recorded as
   * a late settlement; it never reaches the model. Emitted only while the run is still going; after it has
   * finished, terminations are recorded in the state without events.
   */
  case ToolTerminated(command: CommandId, call: ToolCall, outcome: ToolOutcome)

  /** Emitted exactly once, by the transition that finishes the run. */
  case RunFinished(outcome: Outcome)
