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

/** Everything a provider needs for one model call. */
final case class ModelRequest(
    instructions: Option[String],
    messages: Vector[Message],
    tools: Vector[ToolSpec]
) derives ConfiguredCodec,
      CanEqual

/**
 * An instruction from the machine to the interpreter. Commands are derived, not journalled: replay checks
 * that the machine issues the same commands again.
 */
enum Command derives ConfiguredCodec, CanEqual:
  /**
   * Call the model. `attempt` starts at 1 and grows with retries of the same step. `maxOutputTokens` is the
   * output cap the provider must apply: the per-call limit, lowered to what remains of the token budget.
   */
  case CallModel(id: CommandId, request: ModelRequest, attempt: Int, maxOutputTokens: Option[Int])

  /**
   * Execute a tool. Issued at most once per call id (ADR-0015), and for a tool that requires approval only
   * after an approval of this exact call.
   */
  case ExecuteTool(id: CommandId, call: ToolCall)

  /**
   * Ask an approver whether `call` may run. Answered by `Observation.ApprovalDecided` naming this id and this
   * exact call. Executes nothing.
   */
  case RequestApproval(id: CommandId, call: ToolCall)

  /**
   * Stop in-flight work because the run has finished. Outcomes that arrive afterwards are still journalled.
   */
  case Abort(ids: Vector[CommandId])
