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

import io.circe.{Codec, Decoder, Encoder, Printer}
import io.circe.derivation.ConfiguredCodec
import io.circe.syntax.*
import sig.model.JsonConfig.given

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * A fingerprint of one command: the SHA-256 of its canonical JSON (sorted keys, no spaces), in hex. Journals
 * store digests rather than commands, because a `CallModel` carries the whole conversation and storing it at
 * every step would grow the journal quadratically. Replay recomputes the commands and compares digests.
 */
opaque type CommandDigest = String

object CommandDigest:
  private val canonical = Printer.noSpaces.copy(sortKeys = true)

  def of(command: Command): CommandDigest =
    val bytes = MessageDigest
      .getInstance("SHA-256")
      .digest(canonical.print(command.asJson).getBytes(StandardCharsets.UTF_8))
    bytes.iterator.map(b => f"${b & 0xff}%02x").mkString

  extension (d: CommandDigest) def value: String = d
  given CanEqual[CommandDigest, CommandDigest] = CanEqual.derived
  given Codec[CommandDigest] = Codec.from(Decoder.decodeString, Encoder.encodeString)

/**
 * One journalled observation. `sequence` is the order in which the run's sequencer accepted it, from 1: the
 * only order the machine sees (ARCHITECTURE.md section 4.1). `issued` fingerprints the commands the machine
 * issued in response, which is how replay detects divergence. `atEpochMillis` is informational; replay never
 * reads it.
 */
final case class JournalEntry(
    sequence: Long,
    atEpochMillis: Long,
    observation: Observation,
    issued: Vector[CommandDigest]
) derives ConfiguredCodec,
      CanEqual

/** Identifies the journal format, so a reader can refuse one it does not understand. */
final case class JournalHeader(format: Int) derives ConfiguredCodec, CanEqual

/**
 * The record of a run (ADR-0007): every observation in the order the machine saw it, and what the machine
 * issued in response. Plain data with a JSON codec. It contains prompts and tool outputs: treat it as
 * sensitive.
 */
final case class Journal(header: JournalHeader, entries: Vector[JournalEntry])
    derives ConfiguredCodec,
      CanEqual:
  def observations: Vector[Observation] = entries.map(_.observation)
  def size: Int = entries.size
  def isEmpty: Boolean = entries.isEmpty

  /** Appends the entry for `observation`, which produced `transition`. */
  def record(observation: Observation, transition: Transition, atEpochMillis: Long): Journal =
    val entry = JournalEntry(
      entries.size.toLong + 1,
      atEpochMillis,
      observation,
      transition.commands.map(CommandDigest.of)
    )
    copy(entries = entries :+ entry)

object Journal:
  /** The format this version of SIG writes and replays. */
  val currentFormat: Int = 1

  val empty: Journal = Journal(JournalHeader(currentFormat), Vector.empty)

  /**
   * The journal a run over `observations` would record, with zero timestamps. For tests and for building
   * journals by hand; the runtime records its own.
   */
  def of(spec: sig.model.AgentSpec, observations: Iterable[Observation]): Journal =
    observations
      .foldLeft((RunState.initial, empty)) { case ((state, journal), obs) =>
        val t = Machine.transition(spec, state, obs)
        (t.state, journal.record(obs, t, 0L))
      }
      ._2
