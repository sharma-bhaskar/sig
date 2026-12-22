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

/** A tool invocation requested by the model. The arguments are untrusted JSON until a tool decodes them. */
final case class ToolCall(id: CallId, name: ToolName, arguments: Json) derives ConfiguredCodec, CanEqual

/** What the model is told about a tool call. */
enum ToolResultContent derives ConfiguredCodec, CanEqual:
  /** The tool returned this value. */
  case Output(value: Json)

  /** The tool failed, or the call was rejected before execution (unknown tool). */
  case Error(message: String)

  /** The call was not executed because it was denied, by the tool's policy or by the approver. */
  case Denied(reason: String)

  /** The call was not executed because no approval decision could be obtained. */
  case ApprovalUnavailable(reason: String)

  /** Sig stopped waiting before the tool returned; whether its effect happened is unknown. */
  case OutcomeUnknown(reason: UnknownReason)

/** A message in the conversation transcript. Provider-neutral; adapters translate it. */
enum Message derives ConfiguredCodec, CanEqual:
  case User(text: String)
  case Assistant(text: String, toolCalls: Vector[ToolCall])
  case ToolResult(callId: CallId, toolName: ToolName, content: ToolResultContent)
