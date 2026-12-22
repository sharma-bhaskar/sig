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
import org.scalacheck.{Arbitrary, Gen}
import sig.machine.*
import sig.model.*

/** ScalaCheck generators for the model and the journal. Test-only for now; candidates for sig-testkit. */
object Generators:

  val genText: Gen[String] =
    Gen.oneOf(Gen.alphaNumStr, Gen.asciiPrintableStr, Gen.const(""), Gen.const("é ✓ \n"))

  def genJson(depth: Int): Gen[Json] =
    val leaf = Gen.oneOf(
      Gen.const(Json.Null),
      Gen.oneOf(true, false).map(Json.fromBoolean),
      Gen.choose(-1000L, 1000L).map(Json.fromLong),
      genText.map(Json.fromString)
    )
    if depth <= 0 then leaf
    else
      Gen.frequency(
        3 -> leaf,
        1 -> Gen.listOfN(3, genJson(depth - 1)).map(Json.fromValues),
        1 -> Gen.listOfN(3, Gen.zip(Gen.alphaStr, genJson(depth - 1))).map(Json.fromFields)
      )

  val genJson: Gen[Json] = genJson(2)

  val genCommandId: Gen[CommandId] = Gen.choose(1L, 50L).map(CommandId(_))
  val genCallId: Gen[CallId] = Gen.oneOf(Gen.const(""), Gen.identifier).map(CallId(_))
  val genToolName: Gen[ToolName] = Gen.oneOf("search", "refund", "lookup", "missing").map(ToolName(_))

  val genToolCall: Gen[ToolCall] =
    for
      id <- genCallId
      name <- genToolName
      args <- genJson
    yield ToolCall(id, name, args)

  val genUnknownReason: Gen[UnknownReason] = Gen.oneOf(UnknownReason.values.toSeq)

  val genToolOutcome: Gen[ToolOutcome] = Gen.oneOf(
    genJson.map(ToolOutcome.Succeeded(_)),
    genText.map(ToolOutcome.Failed(_)),
    genUnknownReason.map(ToolOutcome.Unknown(_))
  )

  val genToolResultContent: Gen[ToolResultContent] = Gen.oneOf(
    genJson.map(ToolResultContent.Output(_)),
    genText.map(ToolResultContent.Error(_)),
    genUnknownReason.map(ToolResultContent.OutcomeUnknown(_)),
    genText.map(ToolResultContent.Denied(_)),
    genText.map(ToolResultContent.ApprovalUnavailable(_))
  )

  val genMessage: Gen[Message] = Gen.oneOf(
    genText.map(Message.User(_)),
    Gen.zip(genText, Gen.listOfN(2, genToolCall).map(_.toVector)).map(Message.Assistant(_, _)),
    Gen.zip(genCallId, genToolName, genToolResultContent).map(Message.ToolResult(_, _, _))
  )

  val genUsage: Gen[Usage] = Gen.zip(Gen.choose(0L, 100000L), Gen.choose(0L, 100000L)).map(Usage(_, _))

  val genUsageReport: Gen[UsageReport] =
    Gen.oneOf(
      genUsage.map(UsageReport.Observed(_)),
      genUsage.map(UsageReport.Estimated(_))
    )

  val genModelChunk: Gen[ModelChunk] =
    Gen.oneOf(genText.map(ModelChunk.Text(_)), genToolCall.map(ModelChunk.ToolCallChunk(_)))

  val genModelError: Gen[ModelError] = Gen.zip(genText, Gen.oneOf(true, false)).map(ModelError(_, _))

  val genCancelSource: Gen[CancelSource] = Gen.oneOf(CancelSource.values.toSeq)

  val genObservation: Gen[Observation] = Gen.oneOf(
    Gen.listOfN(2, genMessage).map(ms => Observation.Started(ms.toVector)),
    Gen.zip(genCommandId, genModelChunk).map(Observation.ModelChunkReceived(_, _)),
    Gen.zip(genCommandId, Gen.option(genUsage)).map(Observation.ModelCompleted(_, _)),
    Gen.zip(genCommandId, genModelError).map(Observation.ModelFailed(_, _)),
    genCommandId.map(Observation.ToolStarted(_)),
    genCommandId.map(Observation.ToolTimedOut(_)),
    genCommandId.map(Observation.ToolAbandoned(_)),
    Gen.zip(genCommandId, genText).map(Observation.ToolPreparationFailed(_, _)),
    Gen.zip(genCommandId, genToolCall, genText).map(Observation.ApprovalUnavailable(_, _, _)),
    Gen.zip(genCommandId, genToolOutcome).map(Observation.ToolFinished(_, _)),
    Gen
      .zip(
        genCommandId,
        genToolCall,
        Gen.oneOf(Gen.const(ApprovalDecision.Approved), genText.map(ApprovalDecision.Denied(_)))
      )
      .map(Observation.ApprovalDecided(_, _, _)),
    Gen.const(Observation.DeadlineReached),
    genCancelSource.map(Observation.CancelRequested(_))
  )

  val genOutcome: Gen[Outcome] = Gen.oneOf(
    genText.map(Outcome.Succeeded(_)),
    Gen.oneOf(BudgetLimit.values.toSeq).map(l => Outcome.Stopped(StopReason.BudgetExhausted(l))),
    Gen
      .zip(genToolCall, Gen.oneOf(ToolEffect.values.toSeq), genUnknownReason)
      .map((c, e, r) => Outcome.Stopped(StopReason.UnknownToolOutcome(c, e, r))),
    Gen.zip(genToolCall, genText).map((c, r) => Outcome.Stopped(StopReason.ToolDenied(c, r))),
    Gen.zip(genToolCall, genText).map((c, r) => Outcome.Stopped(StopReason.ApprovalUnavailable(c, r))),
    Gen.zip(genText, Gen.choose(1, 5)).map((r, n) => Outcome.Failed(RunError.InvalidModelReply(r, n))),
    Gen.zip(genModelError, Gen.choose(1, 5)).map((e, n) => Outcome.Failed(RunError.ModelFailure(e, n))),
    genText.map(d => Outcome.Failed(RunError.InvalidInput(d))),
    genText.map(d => Outcome.Failed(RunError.ProtocolViolation(d))),
    genCancelSource.map(Outcome.Cancelled(_))
  )

  val genRunEvent: Gen[RunEvent] = Gen.oneOf(
    Gen.zip(genCommandId, genToolCall).map(RunEvent.ToolExecutionStarted(_, _)),
    Gen.zip(genCommandId, genToolCall, genText).map(RunEvent.ToolPreparationFailed(_, _, _)),
    Gen.zip(genCommandId, genToolCall, genText).map(RunEvent.ApprovalUnavailable(_, _, _)),
    Gen.zip(genCommandId, genToolCall).map(RunEvent.ApprovalRequested(_, _)),
    Gen.zip(genCommandId, genToolCall).map(RunEvent.ApprovalGranted(_, _)),
    Gen.zip(genToolCall, genText).map(RunEvent.ToolDenied(_, _)),
    Gen.zip(genCommandId, genText).map(RunEvent.ApprovalIgnored(_, _)),
    Gen.choose(0, 5).map(RunEvent.RunStarted(_)),
    Gen.zip(genCommandId, Gen.choose(1, 9), Gen.choose(1, 3)).map(RunEvent.ModelCallRequested(_, _, _)),
    Gen.zip(genCommandId, genText).map(RunEvent.TextDelta(_, _)),
    Gen.zip(genCommandId, genToolCall).map(RunEvent.ToolCallReceived(_, _)),
    Gen.zip(genCommandId, genUsageReport).map(RunEvent.ModelCallCompleted(_, _)),
    Gen.zip(genCommandId, genModelError, Gen.oneOf(true, false)).map(RunEvent.ModelCallFailed(_, _, _)),
    Gen.zip(genCommandId, genText, Gen.oneOf(true, false)).map(RunEvent.ModelReplyRejected(_, _, _)),
    Gen.zip(genToolCall, genText).map(RunEvent.ToolCallRejected(_, _)),
    Gen.zip(genCommandId, genToolCall).map(RunEvent.ToolExecutionRequested(_, _)),
    Gen.zip(genCommandId, genToolCall, genToolOutcome).map(RunEvent.ToolFinished(_, _, _)),
    Gen.zip(genCommandId, genToolCall, genToolOutcome).map(RunEvent.ToolTerminated(_, _, _)),
    Gen.zip(genCommandId, genToolCall, genUnknownReason).map(RunEvent.ToolCancellationRequested(_, _, _)),
    Gen.zip(genCommandId, genToolCall).map(RunEvent.ToolAbandoned(_, _)),
    genOutcome.map(RunEvent.RunFinished(_))
  )

  given Arbitrary[Observation] = Arbitrary(genObservation)
  given Arbitrary[RunEvent] = Arbitrary(genRunEvent)
  given Arbitrary[Message] = Arbitrary(genMessage)
