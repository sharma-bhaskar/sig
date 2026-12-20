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

package sig.model

import io.circe.Json
import io.circe.derivation.ConfiguredCodec
import JsonConfig.given

/** Whether a tool changes anything outside the run. Decides how an unknown outcome is handled (ADR-0015). */
enum ToolEffect derives ConfiguredCodec:
  case ReadOnly, SideEffecting

/** How a tool responds to cancellation (ADR-0005). Used by the interpreter from increment 8. */
enum CancellationMode derives ConfiguredCodec:
  /** Cancel and wait up to the grace period; then stop waiting and report the outcome as unknown. */
  case Cooperative

  /** Never start after cancellation is requested; if running, wait for it to finish. */
  case Uninterruptible

/**
 * The static description of a tool, as the machine and the model see it. The executable body lives in the
 * interpreter layer.
 */
final case class ToolSpec(
    name: ToolName,
    description: String,
    inputSchema: Json,
    effect: ToolEffect,
    cancellation: CancellationMode
) derives ConfiguredCodec

/**
 * Why Sig does not know a tool's outcome. In each case the tool body had not returned when Sig stopped
 * waiting.
 */
enum UnknownReason derives ConfiguredCodec:
  /** The per-tool timeout elapsed. The body may still be running. */
  case TimedOut

  /** The tool did not stop within the cancellation grace period and was left running. */
  case Abandoned

  /** The run was cancelled while the tool was in flight. */
  case CancelledInFlight

/** The result of executing a tool, as observed by the interpreter. */
enum ToolOutcome derives ConfiguredCodec:
  case Succeeded(output: Json)

  /** The tool body reported failure, or its arguments failed to decode so the body never ran. */
  case Failed(message: String)

  /** See [[UnknownReason]]. Never retried automatically (ADR-0015). */
  case Unknown(reason: UnknownReason)
