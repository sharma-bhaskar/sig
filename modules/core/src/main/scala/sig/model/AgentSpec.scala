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

import scala.concurrent.duration.*

/**
 * Limits for one run (ADR-0006). Enforcement starts in increment 3; increment 2 only records the counters.
 *
 * @param maxModelCalls
 *   every model invocation counts, including retries
 * @param maxToolCalls
 *   every tool execution counts; rejected calls do not, since nothing runs
 * @param maxConcurrentTools
 *   enforced by the interpreter
 * @param deadline
 *   wall time for the whole run, enforced by the interpreter through a `DeadlineReached` observation
 * @param maxTotalTokens
 *   best effort; see ADR-0006
 */
final case class Budget(
    maxModelCalls: Int,
    maxToolCalls: Int,
    maxConcurrentTools: Int,
    deadline: FiniteDuration,
    maxTotalTokens: Option[Long]
)

object Budget:
  val default: Budget = Budget(
    maxModelCalls = 8,
    maxToolCalls = 32,
    maxConcurrentTools = 4,
    deadline = 2.minutes,
    maxTotalTokens = None
  )

/**
 * How often a failed model call is attempted for one step. Each attempt also counts against
 * [[Budget.maxModelCalls]].
 */
final case class RetryPolicy(maxAttemptsPerCall: Int)

object RetryPolicy:
  val default: RetryPolicy = RetryPolicy(maxAttemptsPerCall = 3)

/**
 * The static configuration of an agent: everything the machine needs besides the observations.
 *
 * Construct with [[AgentSpec.of]], which rejects specs the machine cannot run correctly.
 */
final case class AgentSpec private (
    instructions: Option[String],
    tools: Vector[ToolSpec],
    budget: Budget,
    retry: RetryPolicy
):
  private val byName: Map[ToolName, ToolSpec] = tools.iterator.map(t => t.name -> t).toMap

  def tool(name: ToolName): Option[ToolSpec] = byName.get(name)

object AgentSpec:
  def of(
      instructions: Option[String] = None,
      tools: Vector[ToolSpec] = Vector.empty,
      budget: Budget = Budget.default,
      retry: RetryPolicy = RetryPolicy.default
  ): Either[String, AgentSpec] =
    val duplicates = tools.groupBy(_.name).collect { case (n, ts) if ts.size > 1 => n.value }.toVector.sorted
    val unsafeUnknown = tools.collect {
      case t if t.effect == ToolEffect.SideEffecting && t.onUnknown != UnknownOutcomePolicy.Halt =>
        t.name.value
    }
    val problems = Vector(
      Option.when(duplicates.nonEmpty)(s"duplicate tool names: ${duplicates.mkString(", ")}"),
      Option.when(tools.exists(_.name.value.isEmpty))("a tool name is empty"),
      Option.when(unsafeUnknown.nonEmpty)(
        s"side-effecting tools must halt on an unknown outcome (ADR-0015): ${unsafeUnknown.mkString(", ")}"
      ),
      Option.when(budget.maxModelCalls < 1)("budget.maxModelCalls must be at least 1"),
      Option.when(budget.maxToolCalls < 0)("budget.maxToolCalls must not be negative"),
      Option.when(budget.maxConcurrentTools < 1)("budget.maxConcurrentTools must be at least 1"),
      Option.when(budget.deadline <= Duration.Zero)("budget.deadline must be positive"),
      Option.when(budget.maxTotalTokens.exists(_ < 1))("budget.maxTotalTokens must be at least 1"),
      Option.when(retry.maxAttemptsPerCall < 1)("retry.maxAttemptsPerCall must be at least 1")
    ).flatten
    Either.cond(problems.isEmpty, AgentSpec(instructions, tools, budget, retry), problems.mkString("; "))
