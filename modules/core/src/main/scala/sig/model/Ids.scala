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

import io.circe.{Codec, Decoder, Encoder}

/**
 * Identifies a command issued by the machine. Allocated from a counter in the run state, so replay reproduces
 * the same ids.
 */
opaque type CommandId = Long

object CommandId:
  def apply(value: Long): CommandId = value
  extension (id: CommandId) def value: Long = id
  given CanEqual[CommandId, CommandId] = CanEqual.derived
  given Ordering[CommandId] = Ordering.Long
  given Codec[CommandId] = Codec.from(Decoder.decodeLong, Encoder.encodeLong)

/**
 * Identifies a tool call. Assigned by the model provider, so it is untrusted: it may be empty or duplicated.
 */
opaque type CallId = String

object CallId:
  def apply(value: String): CallId = value
  extension (id: CallId) def value: String = id
  given CanEqual[CallId, CallId] = CanEqual.derived
  given Codec[CallId] = Codec.from(Decoder.decodeString, Encoder.encodeString)

/** The name of a tool, as declared in the agent spec and as requested by the model. */
opaque type ToolName = String

object ToolName:
  def apply(value: String): ToolName = value
  extension (name: ToolName) def value: String = name
  given CanEqual[ToolName, ToolName] = CanEqual.derived
  given Codec[ToolName] = Codec.from(Decoder.decodeString, Encoder.encodeString)
