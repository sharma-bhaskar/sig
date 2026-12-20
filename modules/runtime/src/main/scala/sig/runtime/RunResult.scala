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
import sig.model.JsonConfig.given

/**
 * One journalled observation. `sequence` is the order in which the run's sequencer accepted it, from 1: the
 * only order the machine sees (ARCHITECTURE.md section 4.1). `atEpochMillis` is informational; replay never
 * reads it.
 */
final case class JournalEntry(sequence: Long, atEpochMillis: Long, observation: Observation)
    derives ConfiguredCodec

/**
 * The result of a run that the machine finished.
 *
 * `trace` holds every command and event the machine produced and its final state. Events are always complete
 * here, whatever reached the event stream: delivery is best effort (ADR-0016).
 */
final case class RunResult(trace: Trace, journal: Vector[JournalEntry]):
  def state: RunState = trace.state

  /** Always defined: a `RunResult` exists only for a finished run. */
  def outcome: Outcome = trace.state.outcome.getOrElse(sys.error("RunResult for an unfinished run"))

  def events: Vector[RunEvent] = trace.events
  def commands: Vector[Command] = trace.commands
  def observations: Vector[Observation] = journal.map(_.observation)

/**
 * The interpreter itself failed: an internal error, or the run was cancelled from outside its own control
 * path. The machine did not decide an outcome, so none is invented. `partial` and `journal` are the state
 * reached so far; `partial.state` shows the work that was in flight, including side effects whose outcome is
 * unknown.
 */
final class InterpreterFailure(val partial: Trace, val journal: Vector[JournalEntry], cause: Throwable)
    extends RuntimeException(s"the Sig interpreter failed: ${cause.getMessage}", cause)
