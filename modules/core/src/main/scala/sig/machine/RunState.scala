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

/** Text and tool calls received so far from the model call in flight. */
final case class PartialReply(text: String, toolCalls: Vector[ToolCall]) derives CanEqual:
  def append(chunk: ModelChunk): PartialReply = chunk match
    case ModelChunk.Text(delta) => copy(text = text + delta)
    case ModelChunk.ToolCallChunk(call) => copy(toolCalls = toolCalls :+ call)

object PartialReply:
  val empty: PartialReply = PartialReply("", Vector.empty)

/** A tool call in the current batch, in the model's call order. */
enum BatchEntry derives CanEqual:
  /** Waiting for the approver to answer `RequestApproval(command, call)`. Nothing has been executed. */
  case AwaitingApproval(command: CommandId, call: ToolCall)

  /**
   * Allowed to run (automatically, or approved) and waiting for a free execution slot (`maxConcurrentTools`).
   * No command has been issued for it; if the run finishes first, it never runs.
   */
  case Queued(call: ToolCall)

  /**
   * Sent for execution with `ExecuteTool(command, call)`. `started` becomes true when the interpreter
   * confirms, with `ToolStarted`, that the body is about to run. Until then nothing has run.
   */
  case Executing(command: CommandId, call: ToolCall, started: Boolean)

  /** Answered: a result, an error, a denial, or an unknown outcome. */
  case Answered(call: ToolCall, content: ToolResultContent)

  def call: ToolCall

/** Work that was still in flight when the run finished, and was aborted. */
enum InFlight derives CanEqual:
  case ModelCall(command: CommandId)

  /** `started` false: the body never ran, so aborting it leaves nothing unknown. */
  case ToolExecution(command: CommandId, call: ToolCall, started: Boolean)

  /** An approval request still waiting for a decision. Aborting it executes nothing. */
  case Approval(command: CommandId, call: ToolCall)

  def command: CommandId

/**
 * A tool whose outcome Sig does not know (ADR-0015): reported as unknown, or aborted while in flight. Its
 * effect may or may not have happened.
 */
final case class UnknownOutcome(command: CommandId, call: ToolCall, effect: ToolEffect, reason: UnknownReason)
    derives CanEqual

/**
 * The real outcome of a tool whose outcome was unknown, reported after Sig stopped waiting for it. Accounting
 * only: it never resumes the run, never reaches the model, and never changes the terminal outcome.
 */
final case class LateSettlement(command: CommandId, call: ToolCall, outcome: ToolOutcome) derives CanEqual

/**
 * Where a started tool execution is in its lifecycle (ADR-0005). Moves only forwards:
 * `Running → CancelRequested → Abandoned → Terminated`, and any state may go straight to `Terminated`.
 *
 * Cancellation requested, cancellation completed and abandonment are different facts. A run that has finished
 * may still have executions that are not `Terminated`: the run ending does not mean its operations have.
 */
enum ExecutionStatus derives CanEqual:
  /** Started; Sig is waiting for it. */
  case Running

  /**
   * Sig asked the body to stop: because its timeout elapsed (`TimedOut`) or because the run finished
   * (`AbortedInFlight`). It may still be running; it still holds its execution slot.
   */
  case CancelRequested(reason: UnknownReason)

  /**
   * The cancellation grace period elapsed and the body had not stopped, so Sig stopped waiting for it. It may
   * still be running, and it keeps holding its execution slot until it terminates.
   */
  case Abandoned(after: UnknownReason)

  /** The body has stopped, with this outcome (an unknown outcome if it was cancelled part-way). */
  case Terminated(outcome: ToolOutcome)

/** One started tool execution and its lifecycle. */
final case class Execution(command: CommandId, call: ToolCall, effect: ToolEffect, status: ExecutionStatus)
    derives CanEqual:
  def isTerminated: Boolean = status match
    case _: ExecutionStatus.Terminated => true
    case _ => false

  def isAbandoned: Boolean = status match
    case _: ExecutionStatus.Abandoned => true
    case _ => false

/** How an approval request was resolved. */
enum ApprovalResult derives CanEqual:
  /** An approver decided. */
  case Decided(decision: ApprovalDecision)

  /** No decision could be obtained (approval infrastructure failure). Authorizes nothing. */
  case Unavailable(reason: String)

/** An approval resolution the machine applied, for audit. Ignored observations are not recorded here. */
final case class ApprovalRecord(command: CommandId, call: ToolCall, result: ApprovalResult) derives CanEqual

/** Where the run is. */
enum Phase derives CanEqual:
  case NotStarted

  /**
   * `inputEstimate` is Sig's estimate of the request's input tokens, used if the provider reports no usage.
   */
  case AwaitingModel(command: CommandId, attempt: Int, inputEstimate: Long, partial: PartialReply)

  /** Results are written to the transcript in the model's call order once every entry is answered. */
  case AwaitingTools(batch: Vector[BatchEntry])

  /**
   * Terminal and immutable: no later observation changes `outcome` or `aborted`. `aborted` is the work that
   * was in flight when the run finished.
   */
  case Finished(outcome: Outcome, aborted: Vector[InFlight])

/**
 * The machine's state: a plain value that can be printed, compared and, later, persisted.
 *
 * Two kinds of information are kept apart. The execution record (`phase`, `transcript`, counters, `ledger`)
 * is decided by transitions and frozen once the run finishes. The settlement accounting (`unknownOutcomes`,
 * `lateSettlements`) can still grow after the run finishes, as real outcomes of unknown work arrive.
 *
 * @param step
 *   model turns started, from 1; retries do not advance it
 * @param modelCalls
 *   every `CallModel` issued, including retries (ADR-0006)
 * @param toolCalls
 *   every `ExecuteTool` issued
 * @param knownCallIds
 *   tool call ids already present in the conversation. A reply reusing one is rejected, so a call id is sent
 *   for execution at most once per run. Used for membership only, never iterated, so hash ordering cannot
 *   affect determinism.
 * @param approvals
 *   approval decisions applied, in order
 * @param unknownOutcomes
 *   tools whose outcome became unknown, in the order it happened
 * @param lateSettlements
 *   real outcomes that later arrived for unknown tools, in the order observed; at most one per command
 */
final case class RunState(
    phase: Phase,
    transcript: Vector[Message],
    step: Int,
    modelCalls: Int,
    toolCalls: Int,
    nextCommandId: Long,
    knownCallIds: Set[CallId],
    ledger: Vector[LedgerEntry],
    approvals: Vector[ApprovalRecord],
    unknownOutcomes: Vector[UnknownOutcome],
    lateSettlements: Vector[LateSettlement],
    executions: Vector[Execution]
) derives CanEqual:
  def isFinished: Boolean = phase match
    case _: Phase.Finished => true
    case _ => false

  def outcome: Option[Outcome] = phase match
    case Phase.Finished(outcome, _) => Some(outcome)
    case _ => None

  /** Tokens counted against the budget so far: observed figures where reported, estimates otherwise. */
  def tokensCounted: Long = ledger.iterator.map(_.report.counted.total).sum

  /** Started executions whose body has not been seen to stop, whatever the run's phase. */
  def unterminated: Vector[Execution] = executions.filterNot(_.isTerminated)

  /** Executions Sig stopped waiting for that have not terminated. Each still holds an execution slot. */
  def abandonedRunning: Vector[Execution] = executions.filter(_.isAbandoned)

  /**
   * Side-effecting tools whose outcome is unknown and has not settled since: the effects a caller must check.
   */
  def unresolvedSideEffects: Vector[UnknownOutcome] =
    val settled = lateSettlements.map(_.command).toSet
    unknownOutcomes.filter(u => u.effect == ToolEffect.SideEffecting && !settled.contains(u.command))

object RunState:
  val initial: RunState = RunState(
    phase = Phase.NotStarted,
    transcript = Vector.empty,
    step = 0,
    modelCalls = 0,
    toolCalls = 0,
    nextCommandId = 1L,
    knownCallIds = Set.empty,
    ledger = Vector.empty,
    approvals = Vector.empty,
    unknownOutcomes = Vector.empty,
    lateSettlements = Vector.empty,
    executions = Vector.empty
  )

/** The result of one transition: the next state, the commands to perform, and the events to publish. */
final case class Transition(state: RunState, commands: Vector[Command], events: Vector[RunEvent])
    derives CanEqual
