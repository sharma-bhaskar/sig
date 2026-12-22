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
import sig.Fixtures.*
import sig.machine.*
import sig.machine.Observation.*
import sig.model.*

class ReplaySuite extends munit.FunSuite:

  private val hello = Started(Vector(Message.User("Refund A-17.")))
  private val refundCall = ToolCall(CallId("r1"), refund, Json.obj())

  /** A run in which the refund's outcome is unknown: the run stops on it. */
  private val unknownRefund = Vector(
    hello,
    ModelChunkReceived(CommandId(1), ModelChunk.ToolCallChunk(refundCall)),
    ModelCompleted(CommandId(1), None),
    ToolStarted(CommandId(2)),
    ToolFinished(CommandId(2), ToolOutcome.Unknown(UnknownReason.TimedOut))
  )

  test("an unknown tool outcome replays as unknown"):
    val replayed = Replay.run(spec, Journal.of(spec, unknownRefund)).map(_.state)
    assertEquals(
      replayed.map(_.unknownOutcomes.map(u => (u.call, u.reason))),
      Right(Vector(refundCall -> UnknownReason.TimedOut))
    )
    assertEquals(
      replayed.map(_.outcome),
      Right(
        Some(
          Outcome.Stopped(
            StopReason.UnknownToolOutcome(refundCall, ToolEffect.SideEffecting, UnknownReason.TimedOut)
          )
        )
      )
    )

  test(
    "removing a tool makes replay diverge at the first entry, where the model is called with different tools"
  ):
    val replayed = Replay.run(specWith(searchSpec, lookupSpec), Journal.of(spec, unknownRefund))
    replayed match
      case Left(ReplayError.Divergence(1L, `hello`, expected, Vector(_: Command.CallModel))) =>
        assertEquals(expected.size, 1)
      case other => fail(s"expected a divergence at entry 1, got $other")

  test("changing a tool's policy diverges at the first model call, whose request carries the tool specs"):
    Replay.run(specWith(searchSpec, lookupSpec, guardedRefundSpec), Journal.of(spec, unknownRefund)) match
      case Left(ReplayError.Divergence(1L, `hello`, _, Vector(_: Command.CallModel))) => ()
      case other => fail(s"expected a divergence at entry 1, got $other")

  test("a journal in another format is refused"):
    val journal = Journal.of(spec, unknownRefund)
    assertEquals(
      Replay.run(spec, journal.copy(header = JournalHeader(format = 99))),
      Left(ReplayError.UnsupportedFormat(99, Journal.currentFormat))
    )

  test("an edited or truncated journal is refused"):
    val journal = Journal.of(spec, unknownRefund)
    val gap = journal.copy(entries = journal.entries.patch(1, Nil, 1))
    assertEquals(Replay.run(spec, gap), Left(ReplayError.OutOfSequence(2, 3)))

  test("command digests are stable and distinguish commands"):
    val a: Command.ExecuteTool = Command.ExecuteTool(CommandId(2), refundCall)
    assertEquals(CommandDigest.of(a), CommandDigest.of(a.copy()))
    assertNotEquals(CommandDigest.of(a), CommandDigest.of(a.copy(id = CommandId(3))))
    assertEquals(CommandDigest.of(a).value.length, 64)
