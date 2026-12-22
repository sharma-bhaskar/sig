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

import sig.model.AgentSpec

/** Why a journal could not be replayed. */
enum ReplayError derives CanEqual:
  /** The journal was written in a format this version cannot replay. */
  case UnsupportedFormat(found: Int, supported: Int)

  /** Entry `found` appears where entry `expected` should be: the journal was edited or truncated. */
  case OutOfSequence(expected: Long, found: Long)

  /**
   * At entry `sequence`, the machine issued different commands than were recorded: the agent definition or
   * the machine changed since the run. `expected` are the recorded digests, `actual` the commands issued now.
   */
  case Divergence(
      sequence: Long,
      observation: Observation,
      expected: Vector[CommandDigest],
      actual: Vector[Command]
  )

  def message: String = this match
    case UnsupportedFormat(found, supported) =>
      s"journal format $found is not supported (this version reads $supported)"
    case OutOfSequence(expected, found) => s"journal entry $found found where entry $expected was expected"
    case Divergence(sequence, observation, expected, actual) =>
      s"replay diverged at entry $sequence (${observation.productPrefix}): recorded ${expected.size} command(s), " +
        s"the machine now issues ${actual.size}: ${actual.map(_.productPrefix).mkString(", ")}"

/**
 * Replays a journal through the pure machine (ADR-0007). Performs no effects: no model call, tool body,
 * approval, clock read or id generation can happen, because none is reachable from here. Unknown tool
 * outcomes replay as unknown.
 *
 * Replay succeeds when, at every entry, the machine issues commands whose digests equal the recorded ones;
 * the resulting trace (state, commands, events) is then the run's. It fails at the first entry where they
 * differ.
 */
object Replay:
  def run(spec: AgentSpec, journal: Journal): Either[ReplayError, Trace] =
    val start: Either[ReplayError, Trace] = Right(Trace(RunState.initial, Vector.empty, Vector.empty))
    if journal.header.format != Journal.currentFormat then
      Left(ReplayError.UnsupportedFormat(journal.header.format, Journal.currentFormat))
    else
      journal.entries.zipWithIndex.foldLeft(start) { case (acc, (entry, index)) =>
        acc.flatMap { trace =>
          val expected = index.toLong + 1
          val t = Machine.transition(spec, trace.state, entry.observation)
          if entry.sequence != expected then Left(ReplayError.OutOfSequence(expected, entry.sequence))
          else if t.commands.map(CommandDigest.of) != entry.issued then
            Left(ReplayError.Divergence(entry.sequence, entry.observation, entry.issued, t.commands))
          else Right(Trace(t.state, trace.commands ++ t.commands, trace.events ++ t.events))
        }
      }
