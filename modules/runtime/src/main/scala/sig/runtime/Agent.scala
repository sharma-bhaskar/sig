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

package sig.runtime

import cats.{Applicative, Defer}
import sig.machine.*
import sig.model.*

/**
 * What an approver is asked: the exact call, the command it belongs to, and the tool's static description.
 */
final case class ApprovalRequest(command: CommandId, call: ToolCall, tool: ToolSpec) derives CanEqual

/**
 * Decides whether an approval-required tool call may run (ADR-0013). The interpreter attaches the requested
 * call to the decision itself, so an approver cannot approve different arguments than it was asked about.
 *
 * An approver that fails (raises an error) gave no decision. The run records `ApprovalUnavailable`, which is
 * kept distinct from a denial in the record but, like a denial, authorizes nothing: the call does not run.
 */
trait Approver[F[_]]:
  def decide(request: ApprovalRequest): F[ApprovalDecision]

object Approver:
  def apply[F[_]](f: ApprovalRequest => F[ApprovalDecision]): Approver[F] = f(_)

  /** The default: nothing that requires approval ever runs. */
  def denyAll[F[_]: Applicative]: Approver[F] = denying("no approver is configured")

  def denying[F[_]: Applicative](reason: String): Approver[F] =
    _ => Applicative[F].pure(ApprovalDecision.Denied(reason))

  /** Approves everything. For tests and trusted, offline tools only. */
  def allowAll[F[_]: Applicative]: Approver[F] = _ => Applicative[F].pure(ApprovalDecision.Approved)

  /** Runs `approver` lazily, so an approver that throws while building its effect still fails inside `F`. */
  private[runtime] def guarded[F[_]: Defer](approver: Approver[F]): Approver[F] =
    request => Defer[F].defer(approver.decide(request))

/**
 * Everything needed to run an agent: the validated `AgentSpec` the machine runs, the model, the tool
 * implementations and the approver. Built with `Agent.of`, which guarantees that every tool the spec declares
 * has exactly one implementation.
 */
final class Agent[F[_]] private (
    val spec: AgentSpec,
    val model: ChatModel[F],
    val tools: Map[ToolName, Tool[F, ?, ?]],
    val approver: Approver[F]
)

/** One reason `Agent.of` refused an agent. */
enum AgentProblem derives CanEqual:
  /** The spec built from the tools and settings is invalid. */
  case InSpec(problem: SpecProblem)
  case NonPositiveTimeout(tools: Vector[ToolName])

  /** An uninterruptible tool is never cancelled, so a timeout could not be honoured (ADR-0005). */
  case TimeoutOnUninterruptible(tools: Vector[ToolName])

  def message: String = this match
    case InSpec(problem) => problem.message
    case NonPositiveTimeout(tools) => s"tool timeouts must be positive: ${tools.map(_.value).mkString(", ")}"
    case TimeoutOnUninterruptible(tools) =>
      s"an uninterruptible tool cannot have a timeout: ${tools.map(_.value).mkString(", ")}"

/** `Agent.of` refused an agent. Never empty. An exception too, so `F.fromEither(Agent.of(...))` works. */
final case class InvalidAgent(problems: Vector[AgentProblem])
    extends IllegalArgumentException(problems.map(_.message).mkString("; ")) derives CanEqual

object Agent:
  def of[F[_]: Applicative](
      model: ChatModel[F],
      tools: Vector[Tool[F, ?, ?]] = Vector.empty,
      approver: Option[Approver[F]] = None,
      instructions: Option[String] = None,
      budget: Budget = Budget.default,
      retry: RetryPolicy = RetryPolicy.default,
      onDenial: DenialPolicy = DenialPolicy.ReportToModel
  ): Either[InvalidAgent, Agent[F]] =
    val badTimeouts = tools.collect { case t if t.timeout.exists(_.length <= 0) => t.name }
    val uninterruptibleTimeouts = tools.collect {
      case t if t.timeout.nonEmpty && t.spec.cancellation == CancellationMode.Uninterruptible => t.name
    }
    val own = Vector(
      Option.when(badTimeouts.nonEmpty)(AgentProblem.NonPositiveTimeout(badTimeouts)),
      Option.when(uninterruptibleTimeouts.nonEmpty)(
        AgentProblem.TimeoutOnUninterruptible(uninterruptibleTimeouts)
      )
    ).flatten
    AgentSpec.of(instructions, tools.map(_.spec), budget, retry, onDenial) match
      case Right(spec) if own.isEmpty =>
        Right(
          new Agent(spec, model, tools.map(t => t.name -> t).toMap, approver.getOrElse(Approver.denyAll[F]))
        )
      case Right(_) => Left(InvalidAgent(own))
      case Left(invalid) => Left(InvalidAgent(invalid.problems.map(AgentProblem.InSpec(_)) ++ own))
