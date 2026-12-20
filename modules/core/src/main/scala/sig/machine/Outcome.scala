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
enum BudgetLimit derives ConfiguredCodec:
  case ModelCalls, ToolCalls, TotalTokens, WallTime

/** An expected reason to stop before success. Not an error. */
enum StopReason derives ConfiguredCodec:
  case BudgetExhausted(limit: BudgetLimit)

  /** A side-effecting tool's outcome is unknown; the run stops rather than risk repeating it (ADR-0015). */
  case UnknownSideEffect(call: ToolCall, reason: UnknownReason)

/** A failure of the run itself. */
enum RunError derives ConfiguredCodec:
  /** The model failed and no attempts remain, or the failure was not retryable. */
  case ModelFailure(error: ModelError, attempts: Int)

  /** The run's input was unusable, for example an empty conversation. */
  case InvalidInput(detail: String)

  /** An observation did not fit the run's state. Indicates an interpreter or adapter bug. */
  case ProtocolViolation(detail: String)

/** The terminal result of a run. */
enum Outcome derives ConfiguredCodec:
  /** The model produced a final answer. Typed outputs arrive in M2. */
  case Succeeded(text: String)

  case Stopped(reason: StopReason)
  case Failed(error: RunError)
  case Cancelled(source: CancelSource)
