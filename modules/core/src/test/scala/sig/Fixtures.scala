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

package sig

import io.circe.Json
import sig.machine.*
import sig.model.*

/** A small agent and helpers shared by the machine tests. */
object Fixtures:
  val search: ToolName = ToolName("search")
  val lookup: ToolName = ToolName("lookup")
  val refund: ToolName = ToolName("refund")

  private val schema = Json.obj("type" -> Json.fromString("object"))

  val searchSpec: ToolSpec = ToolSpec.readOnly(search, "the search tool", schema)
  val lookupSpec: ToolSpec = ToolSpec.readOnly(lookup, "the lookup tool", schema)

  /** Set to run automatically, so tests of execution semantics need no approval step. */
  val refundSpec: ToolSpec =
    ToolSpec.sideEffecting(refund, "the refund tool", schema).copy(policy = ToolPolicy.Auto)

  /** The default for a side-effecting tool: requires approval. */
  val guardedRefundSpec: ToolSpec = ToolSpec.sideEffecting(refund, "the refund tool", schema)

  def specWith(tools: ToolSpec*): AgentSpec = AgentSpec
    .of(instructions = Some("You are a support agent."), tools = tools.toVector, retry = RetryPolicy(2))
    .fold(e => sys.error(e), identity)

  val spec: AgentSpec = specWith(searchSpec, lookupSpec, refundSpec)

  /** The request the machine sends for `messages` under `spec`. */
  def request(messages: Vector[Message], s: AgentSpec = spec): ModelRequest =
    ModelRequest(s.instructions, messages, s.tools)

  /** The usage Sig records for a call the provider reported nothing about. */
  def estimated(messages: Vector[Message], received: PartialReply = PartialReply.empty): UsageReport =
    UsageReport.Estimated(Usage(TokenEstimate.ofRequest(request(messages)), TokenEstimate.ofReply(received)))

  val hello: Vector[Message] = Vector(Message.User("Where is order A-17?"))

  def call(id: String, name: ToolName, args: Json = Json.obj()): ToolCall = ToolCall(CallId(id), name, args)

  def cmd(n: Long): CommandId = CommandId(n)

  /**
   * Runs the machine over `observations` and returns the last state with every transition, for inspection.
   */
  def steps(observations: Observation*): (RunState, Vector[Transition]) = stepsWith(spec, observations*)

  def stepsWith(s: AgentSpec, observations: Observation*): (RunState, Vector[Transition]) =
    observations.foldLeft((RunState.initial, Vector.empty[Transition])) { case ((state, acc), obs) =>
      val t = Machine.transition(s, state, obs)
      (t.state, acc :+ t)
    }

  def outcomeOf(observations: Observation*): Option[Outcome] = Machine.run(spec, observations).state.outcome
