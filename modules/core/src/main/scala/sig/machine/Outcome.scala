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

/** The limit that stopped a run. */
enum BudgetLimit derives ConfiguredCodec, CanEqual:
  case ModelCalls, ToolCalls, TotalTokens, WallTime

/** An expected reason to stop before success. Not an error. */
enum StopReason derives ConfiguredCodec, CanEqual:
  case BudgetExhausted(limit: BudgetLimit)

  /**
   * A tool's outcome is unknown and its policy is to halt: always for side-effecting tools, optionally for
   * read-only ones (ADR-0015).
   */
  case UnknownToolOutcome(call: ToolCall, effect: ToolEffect, reason: UnknownReason)

  /** A tool call was denied and the spec's denial policy is to halt. */
  case ToolDenied(call: ToolCall, reason: String)

  /** No approval decision could be obtained for a call and the spec's denial policy is to halt. */
  case ApprovalUnavailable(call: ToolCall, reason: String)

/** A failure of the run itself. */
enum RunError derives ConfiguredCodec, CanEqual:
  /** The model failed and no attempts remain, or the failure was not retryable. */
  case ModelFailure(error: ModelError, attempts: Int)

  /**
   * The model's replies could not be used safely (for example ambiguous tool call ids) and no attempts
   * remain.
   */
  case InvalidModelReply(reason: String, attempts: Int)

  /** The run's input was unusable, for example an empty conversation. */
  case InvalidInput(detail: String)

  /** An observation did not fit the run's state. Indicates an interpreter or adapter bug. */
  case ProtocolViolation(detail: String)

/**
 * The terminal result of a run. Decided once by the transition that finishes the run and never changed
 * afterwards, whatever arrives later (late settlements are accounted separately in [[RunState]]).
 */
enum Outcome derives ConfiguredCodec, CanEqual:
  /** The model produced a final answer. Typed outputs arrive in M2. */
  case Succeeded(text: String)

  case Stopped(reason: StopReason)
  case Failed(error: RunError)
  case Cancelled(source: CancelSource)
