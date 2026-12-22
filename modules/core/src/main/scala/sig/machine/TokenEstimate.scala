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

import sig.model.*

/**
 * Sig's own token estimate, used before a call (to decide whether it fits the budget) and when a provider
 * reports no usage. Roughly four characters per token plus a small per-message overhead.
 *
 * It is deliberately simple, deterministic and model-independent: it is part of the pure machine, so changing
 * it changes replay. It is not accurate for any particular tokenizer; ADR-0006 explains why token limits are
 * best effort. Provider token-counting APIs may refine estimates in the interpreter later.
 */
object TokenEstimate:
  private val perMessageOverhead = 4L

  def ofText(text: String): Long = (text.length.toLong + 3) / 4

  def ofRequest(request: ModelRequest): Long =
    request.instructions.fold(0L)(ofText) +
      request.messages.iterator.map(ofMessage).sum +
      request.tools.iterator
        .map(t => ofText(t.name.value) + ofText(t.description) + ofText(t.inputSchema.noSpaces))
        .sum

  def ofReply(reply: PartialReply): Long = ofText(reply.text) + reply.toolCalls.iterator.map(ofCall).sum

  private def ofCall(call: ToolCall): Long = ofText(call.name.value) + ofText(call.arguments.noSpaces)

  private def ofMessage(message: Message): Long = perMessageOverhead + (message match
    case Message.User(text) => ofText(text)
    case Message.Assistant(text, calls) => ofText(text) + calls.iterator.map(ofCall).sum
    case Message.ToolResult(_, _, content) =>
      content match
        case ToolResultContent.Output(value) => ofText(value.noSpaces)
        case ToolResultContent.Error(message) => ofText(message)
        case ToolResultContent.Denied(reason) => ofText(reason)
        case ToolResultContent.ApprovalUnavailable(reason) => ofText(reason)
        case ToolResultContent.OutcomeUnknown(reason) => ofText(reason.toString))
