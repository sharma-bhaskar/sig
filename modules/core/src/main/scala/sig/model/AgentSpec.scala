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

import io.circe.derivation.ConfiguredCodec
import JsonConfig.given
import scala.concurrent.duration.*

/**
 * Limits for one run (ADR-0006). The machine enforces the counts, the token limit and tool concurrency before
 * it issues a command, so no command it emits can exceed them; the interpreter enforces wall time.
 *
 * @param maxModelCalls
 *   every model invocation counts, including retries and rejected replies. At least 1.
 * @param maxToolCalls
 *   every tool execution counts; calls answered without running (unknown tool, denied) do not. 0 forbids tool
 *   execution: the first reply that wants to run a tool stops the run.
 * @param maxConcurrentTools
 *   tool executions in flight at once. The machine queues the rest of a batch and sends them, in the model's
 *   call order, as executions finish. At least 1.
 * @param deadline
 *   wall time for the whole run, enforced by the interpreter through a `DeadlineReached` observation
 * @param maxTotalTokens
 *   best effort (ADR-0006): a call is issued only if tokens already counted plus the estimate of its input
 *   leave room for at least one output token, and its output is capped at the room left. A provider's real
 *   input count can exceed Sig's estimate, so the observed total can overshoot by that estimation error.
 * @param maxOutputTokensPerCall
 *   the output cap passed to the provider on every call; providers enforce it. Must not exceed
 *   `maxTotalTokens`.
 */
final case class Budget(
    maxModelCalls: Int,
    maxToolCalls: Int,
    maxConcurrentTools: Int,
    deadline: FiniteDuration,
    maxTotalTokens: Option[Long],
    maxOutputTokensPerCall: Option[Int]
) derives CanEqual

object Budget:
  val default: Budget = Budget(
    maxModelCalls = 8,
    maxToolCalls = 32,
    maxConcurrentTools = 4,
    deadline = 2.minutes,
    maxTotalTokens = None,
    maxOutputTokensPerCall = None
  )

/**
 * How often a failed model call is attempted for one step. Each attempt also counts against
 * [[Budget.maxModelCalls]].
 */
final case class RetryPolicy(maxAttemptsPerCall: Int) derives CanEqual

object RetryPolicy:
  val default: RetryPolicy = RetryPolicy(maxAttemptsPerCall = 3)

/** What the run does when a tool call is denied, by its policy or by the approver (ADR-0013). */
enum DenialPolicy derives ConfiguredCodec, CanEqual:
  /** Tell the model the call was denied, as a structured result, and continue. */
  case ReportToModel

  /** Stop the run with `Stopped(ToolDenied)`. Nothing else from the batch starts. */
  case Halt

/** A configuration setting that `AgentSpec.of` checks. */
enum Setting derives CanEqual:
  case MaxModelCalls, MaxToolCalls, MaxConcurrentTools, Deadline, MaxTotalTokens, MaxOutputTokensPerCall,
    MaxAttemptsPerCall

/** One reason a spec cannot be run correctly. Values, so callers can match on them rather than parse text. */
enum SpecProblem derives CanEqual:
  case DuplicateToolNames(names: Vector[ToolName])
  case EmptyToolName

  /** Side-effecting tools must halt on an unknown outcome (ADR-0015). */
  case UnknownSideEffectNotHalting(tools: Vector[ToolName])

  /** `setting` is outside its allowed range, described by `requirement`. */
  case OutOfRange(setting: Setting, requirement: String)

  def message: String = this match
    case DuplicateToolNames(names) => s"duplicate tool names: ${names.map(_.value).mkString(", ")}"
    case EmptyToolName => "a tool name is empty"
    case UnknownSideEffectNotHalting(tools) =>
      s"side-effecting tools must halt on an unknown outcome (ADR-0015): ${tools.map(_.value).mkString(", ")}"
    case OutOfRange(setting, requirement) => s"$setting $requirement"

/** `AgentSpec.of` refused a spec. Never empty. An exception too, so it can be raised as it is. */
final case class InvalidAgentSpec(problems: Vector[SpecProblem])
    extends IllegalArgumentException(problems.map(_.message).mkString("; ")) derives CanEqual

/**
 * The static configuration of an agent: everything the machine needs besides the observations.
 *
 * Construct with [[AgentSpec.of]], which rejects specs the machine cannot run correctly.
 */
final case class AgentSpec private (
    instructions: Option[String],
    tools: Vector[ToolSpec],
    budget: Budget,
    retry: RetryPolicy,
    onDenial: DenialPolicy
) derives CanEqual:
  private val byName: Map[ToolName, ToolSpec] = tools.iterator.map(t => t.name -> t).toMap

  def tool(name: ToolName): Option[ToolSpec] = byName.get(name)

object AgentSpec:
  def of(
      instructions: Option[String] = None,
      tools: Vector[ToolSpec] = Vector.empty,
      budget: Budget = Budget.default,
      retry: RetryPolicy = RetryPolicy.default,
      onDenial: DenialPolicy = DenialPolicy.ReportToModel
  ): Either[InvalidAgentSpec, AgentSpec] =
    import Setting.*
    val duplicates =
      tools.groupBy(_.name).collect { case (n, ts) if ts.size > 1 => n }.toVector.sortBy(_.value)
    val unsafeUnknown = tools.collect {
      case t if t.effect == ToolEffect.SideEffecting && t.onUnknown != UnknownOutcomePolicy.Halt => t.name
    }
    def outOfRange(broken: Boolean, setting: Setting, requirement: String) =
      Option.when(broken)(SpecProblem.OutOfRange(setting, requirement))
    val problems = Vector(
      Option.when(duplicates.nonEmpty)(SpecProblem.DuplicateToolNames(duplicates)),
      Option.when(tools.exists(_.name.value.isEmpty))(SpecProblem.EmptyToolName),
      Option.when(unsafeUnknown.nonEmpty)(SpecProblem.UnknownSideEffectNotHalting(unsafeUnknown)),
      outOfRange(budget.maxModelCalls < 1, MaxModelCalls, "must be at least 1"),
      outOfRange(budget.maxToolCalls < 0, MaxToolCalls, "must not be negative"),
      outOfRange(budget.maxConcurrentTools < 1, MaxConcurrentTools, "must be at least 1"),
      outOfRange(budget.deadline <= Duration.Zero, Deadline, "must be positive"),
      outOfRange(budget.maxTotalTokens.exists(_ < 1), MaxTotalTokens, "must be at least 1"),
      outOfRange(budget.maxOutputTokensPerCall.exists(_ < 1), MaxOutputTokensPerCall, "must be at least 1"),
      outOfRange(
        budget.maxOutputTokensPerCall.zip(budget.maxTotalTokens).exists((per, total) => per > total),
        MaxOutputTokensPerCall,
        "must not exceed MaxTotalTokens"
      ),
      outOfRange(retry.maxAttemptsPerCall < 1, MaxAttemptsPerCall, "must be at least 1")
    ).flatten
    Either.cond(
      problems.isEmpty,
      AgentSpec(instructions, tools, budget, retry, onDenial),
      InvalidAgentSpec(problems)
    )
