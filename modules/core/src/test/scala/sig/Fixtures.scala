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

  private def tool(name: ToolName, effect: ToolEffect) =
    ToolSpec(
      name,
      s"the $name tool",
      Json.obj("type" -> Json.fromString("object")),
      effect,
      CancellationMode.Cooperative
    )

  val spec: AgentSpec = AgentSpec
    .of(
      instructions = Some("You are a support agent."),
      tools = Vector(
        tool(search, ToolEffect.ReadOnly),
        tool(lookup, ToolEffect.ReadOnly),
        tool(refund, ToolEffect.SideEffecting)
      ),
      retry = RetryPolicy(maxAttemptsPerCall = 2)
    )
    .fold(e => sys.error(e), identity)

  val hello: Vector[Message] = Vector(Message.User("Where is order A-17?"))

  def call(id: String, name: ToolName, args: Json = Json.obj()): ToolCall = ToolCall(CallId(id), name, args)

  def cmd(n: Long): CommandId = CommandId(n)

  /**
   * Runs the machine over `observations` and returns the last state with every transition, for inspection.
   */
  def steps(observations: Observation*): (RunState, Vector[Transition]) =
    observations.foldLeft((RunState.initial, Vector.empty[Transition])) { case ((state, acc), obs) =>
      val t = Machine.transition(spec, state, obs)
      (t.state, acc :+ t)
    }

  def outcomeOf(observations: Observation*): Option[Outcome] = Machine.run(spec, observations).state.outcome
