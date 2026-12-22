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

package sig.examples

import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*
import sig.machine.*
import sig.machine.Observation.*
import sig.model.*

/**
 * Drives the pure state machine by hand, with no effects, no model and no tools.
 *
 * Scenario: a support agent looks up an order (read-only) and issues a refund (side-effecting) in parallel.
 * The lookup succeeds, the refund times out, so its outcome is unknown and the run stops instead of risking a
 * second refund (ADR-0015). Later the refund's real result arrives and is recorded. Finally the journal is
 * written to JSON, read back, and replayed through the machine, producing an identical trace.
 *
 * Run with `sbt examples/run`.
 */
object PureMachineDemo:

  private val lookup = ToolName("lookup_order")
  private val refund = ToolName("refund")
  private val anyObject = Json.obj("type" -> Json.fromString("object"))

  private val spec: AgentSpec = AgentSpec
    .of(
      instructions = Some("You are a support agent for ACME."),
      tools = Vector(
        ToolSpec.readOnly(lookup, "Look up an order", anyObject),
        // Side-effecting: requires approval and halts on an unknown outcome by default.
        ToolSpec
          .sideEffecting(refund, "Refund an order", anyObject)
          .copy(cancellation = CancellationMode.Uninterruptible)
      )
    )
    .fold(e => throw e, identity)

  private val lookupCall = ToolCall(CallId("call_1"), lookup, Json.obj("orderId" -> "A-17".asJson))
  private val refundCall =
    ToolCall(CallId("call_2"), refund, Json.obj("orderId" -> "A-17".asJson, "cents" -> 1999.asJson))

  /** What an interpreter would observe, in the order it observed it. */
  private val journal: Vector[Observation] = Vector(
    Started(Vector(Message.User("Order A-17 arrived broken. Please refund it."))),
    ModelChunkReceived(CommandId(1), ModelChunk.Text("Let me check the order and refund it.")),
    ModelChunkReceived(CommandId(1), ModelChunk.ToolCallChunk(lookupCall)),
    ModelChunkReceived(CommandId(1), ModelChunk.ToolCallChunk(refundCall)),
    ModelCompleted(CommandId(1), Some(Usage(inputTokens = 412, outputTokens = 61))),
    ToolStarted(CommandId(2)),
    ToolFinished(CommandId(2), ToolOutcome.Succeeded(Json.obj("status" -> "delivered".asJson))),
    // A decision about different arguments authorizes nothing; then the exact call is approved.
    ApprovalDecided(
      CommandId(3),
      refundCall.copy(arguments = Json.obj("cents" -> 999999.asJson)),
      ApprovalDecision.Approved
    ),
    ApprovalDecided(CommandId(3), refundCall, ApprovalDecision.Approved),
    ToolStarted(CommandId(4)),
    ToolFinished(CommandId(4), ToolOutcome.Unknown(UnknownReason.TimedOut)),
    ToolFinished(CommandId(4), ToolOutcome.Succeeded(Json.obj("refundId" -> "R-9001".asJson)))
  )

  def main(args: Array[String]): Unit =
    println("Pure machine demo: each observation, then the commands and events it produced\n")
    val last = journal.zipWithIndex.foldLeft(RunState.initial) { case (state, (obs, i)) =>
      val t = Machine.transition(spec, state, obs)
      println(s"${i + 1}. ${show(obs)}")
      t.commands.foreach(c => println(s"     command  ${show(c)}"))
      t.events.foreach(e => println(s"     event    ${show(e)}"))
      if t.state.lateSettlements.size > state.lateSettlements.size then
        println("     (run already finished: recorded as a late settlement, no commands or events)")
      else if t.commands.isEmpty && t.events.isEmpty then println("     (no commands or events)")
      t.state
    }

    println(s"\nOutcome:          ${last.outcome.fold("still running")(show)}")
    println(s"Model calls:      ${last.modelCalls}, tool executions: ${last.toolCalls}")
    println(
      s"Unknown outcomes: ${last.unknownOutcomes.map(u => s"${u.call.name.value} (${u.reason})").mkString(", ")}"
    )
    println(
      s"Late settlements: ${last.lateSettlements.map(s => s"${s.call.name.value} -> ${show(s.outcome)}").mkString(", ")}"
    )

    val json = journal.asJson.spaces2
    val replayed = decode[Vector[Observation]](json).map(obs => Machine.run(spec, obs))
    val original = Machine.run(spec, journal)
    println(s"\nJournal: ${journal.size} observations, ${json.length} bytes of JSON")
    println(s"Replay from JSON reproduces the identical trace: ${replayed == Right(original)}")
    if replayed != Right(original) then sys.exit(1)

  private def show(value: Any): String =
    val text = value.toString.replaceAll("\\s+", " ")
    if text.length <= 150 then text else text.take(147) + "..."
