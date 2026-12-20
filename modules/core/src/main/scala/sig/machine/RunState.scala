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
final case class PartialReply(text: String, toolCalls: Vector[ToolCall]):
  def append(chunk: ModelChunk): PartialReply = chunk match
    case ModelChunk.Text(delta) => copy(text = text + delta)
    case ModelChunk.ToolCallChunk(call) => copy(toolCalls = toolCalls :+ call)

object PartialReply:
  val empty: PartialReply = PartialReply("", Vector.empty)

/** A tool call in the current batch: either sent for execution or answered without running. */
enum BatchEntry:
  case Executing(command: CommandId, call: ToolCall)
  case Answered(call: ToolCall, content: ToolResultContent)

  def call: ToolCall

/** Work that was still in flight when the run finished. Its effect may or may not have happened. */
enum InFlight:
  case ModelCall(command: CommandId)
  case ToolExecution(command: CommandId, call: ToolCall)

  def command: CommandId

/** A tool whose outcome Sig does not know (ADR-0015). It may still settle later. */
final case class UnknownOutcome(command: CommandId, call: ToolCall, reason: UnknownReason)

/**
 * The real outcome of a tool that was earlier unknown or aborted, reported after Sig stopped waiting for it.
 * It is recorded for inspection and never changes what the run decided.
 */
final case class LateSettlement(command: CommandId, call: ToolCall, outcome: ToolOutcome)

/** Where the run is. */
enum Phase:
  case NotStarted

  case AwaitingModel(command: CommandId, attempt: Int, partial: PartialReply)

  /**
   * Entries keep the model's call order; results are written to the transcript in that order once all are in.
   */
  case AwaitingTools(batch: Vector[BatchEntry])

  /** Terminal. `unresolved` lists in-flight work that was aborted. */
  case Finished(outcome: Outcome, unresolved: Vector[InFlight])

/**
 * The machine's state: a plain value that can be printed, compared and, later, persisted.
 *
 * @param step
 *   model turns started, from 1; retries do not advance it
 * @param modelCalls
 *   every `CallModel` issued, including retries (ADR-0006)
 * @param toolCalls
 *   every `ExecuteTool` issued
 * @param executedCallIds
 *   call ids already used, in the input conversation or sent for execution, so none is executed twice
 *   (ADR-0015). Used for membership only, never iterated, so hash ordering cannot affect determinism.
 * @param unknownOutcomes
 *   tools whose outcome was reported as unknown, in the order reported
 * @param lateSettlements
 *   real outcomes that arrived later for unknown or aborted tools, in the order observed
 */
final case class RunState(
    phase: Phase,
    transcript: Vector[Message],
    step: Int,
    modelCalls: Int,
    toolCalls: Int,
    nextCommandId: Long,
    executedCallIds: Set[CallId],
    ledger: Vector[LedgerEntry],
    unknownOutcomes: Vector[UnknownOutcome],
    lateSettlements: Vector[LateSettlement]
):
  def isFinished: Boolean = phase match
    case _: Phase.Finished => true
    case _ => false

  def outcome: Option[Outcome] = phase match
    case Phase.Finished(outcome, _) => Some(outcome)
    case _ => None

object RunState:
  val initial: RunState = RunState(
    phase = Phase.NotStarted,
    transcript = Vector.empty,
    step = 0,
    modelCalls = 0,
    toolCalls = 0,
    nextCommandId = 1L,
    executedCallIds = Set.empty,
    ledger = Vector.empty,
    unknownOutcomes = Vector.empty,
    lateSettlements = Vector.empty
  )

/** The result of one transition: the next state, the commands to perform, and the events to publish. */
final case class Transition(state: RunState, commands: Vector[Command], events: Vector[RunEvent])
