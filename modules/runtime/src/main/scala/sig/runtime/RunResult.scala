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

import io.circe.derivation.ConfiguredCodec
import sig.machine.*
import sig.model.{AgentSpec, ToolEffect, UnknownReason}
import sig.model.JsonConfig.given

/**
 * One journalled observation. `sequence` is the order in which the run's sequencer accepted it, from 1: the
 * only order the machine sees (ARCHITECTURE.md section 4.1). `atEpochMillis` is informational; replay never
 * reads it.
 */
final case class JournalEntry(sequence: Long, atEpochMillis: Long, observation: Observation)
    derives ConfiguredCodec,
      CanEqual

/**
 * The result of a run that the machine finished.
 *
 * `trace` holds every command and event the machine produced and its final state. Events are always complete
 * here, whatever reached the event stream: delivery is best effort (ADR-0016).
 */
final case class RunResult private (trace: Trace, journal: Vector[JournalEntry], outcome: Outcome)
    derives CanEqual:
  def state: RunState = trace.state

  def events: Vector[RunEvent] = trace.events
  def commands: Vector[Command] = trace.commands
  def observations: Vector[Observation] = journal.map(_.observation)

object RunResult:
  /** The result of a run, if the machine has finished it: a `RunResult` only ever holds a decided outcome. */
  def finished(trace: Trace, journal: Vector[JournalEntry]): Option[RunResult] =
    trace.state.outcome.map(RunResult(trace, journal, _))

/**
 * The interpreter itself failed: an internal error, or the run was cancelled from outside its own control
 * path. The machine did not decide an outcome, so none is invented. `partial` and `journal` are the state
 * reached so far.
 *
 * `unresolved` preserves the uncertainty: every tool whose effect may have happened and whose outcome Sig
 * does not know. That is each tool the machine had accepted as started and that had not finished when the
 * interpreter failed (the teardown aborted it, so it is reported as `AbortedInFlight`), plus any unknown
 * outcome already recorded and not settled since. It may over-approximate (a tool accepted as started whose
 * body never got to run) but never omits a tool that ran. Do not repeat these calls without reconciling them
 * (ADR-0015, ADR-0017).
 */
final class InterpreterFailure(
    val partial: Trace,
    val journal: Vector[JournalEntry],
    val unresolved: Vector[UnknownOutcome],
    cause: Throwable
) extends RuntimeException(s"the Sig interpreter failed: ${cause.getMessage}", cause):

  /** The unresolved tools that may have changed something outside the run. */
  def unresolvedSideEffects: Vector[UnknownOutcome] = unresolved.filter(_.effect == ToolEffect.SideEffecting)

object InterpreterFailure:
  /** The unresolved tools of a run stopped in `state` by an interpreter failure. */
  private[runtime] def unresolvedIn(spec: AgentSpec, state: RunState): Vector[UnknownOutcome] =
    val settled = state.lateSettlements.map(_.command).toSet
    val recorded = state.unknownOutcomes.filterNot(u => settled.contains(u.command))
    val inFlight = state.phase match
      case Phase.AwaitingTools(batch) =>
        batch.collect { case BatchEntry.Executing(cmd, call, true) =>
          val effect = spec.tool(call.name).fold(ToolEffect.SideEffecting)(_.effect)
          UnknownOutcome(cmd, call, effect, UnknownReason.AbortedInFlight)
        }
      case _ => Vector.empty
    recorded ++ inFlight
