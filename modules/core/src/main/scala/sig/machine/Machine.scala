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

/** The folded result of running the machine over a sequence of observations. */
final case class Trace(state: RunState, commands: Vector[Command], events: Vector[RunEvent])

/**
 * The pure agent state machine (ADR-0002).
 *
 * `transition` is total and deterministic: it never throws, reads no clock and performs no effects. Anything
 * that does not fit the current state finishes the run with [[RunError.ProtocolViolation]].
 *
 * Budget limits (increment 3) and approval (increment 4) are not enforced yet; the counters they need are
 * kept.
 */
object Machine:

  def transition(spec: AgentSpec, state: RunState, obs: Observation): Transition =
    state.phase match
      case finished: Phase.Finished => absorb(state, finished, obs)
      case phase => active(spec, state, phase, obs)

  /** Folds `transition` over `observations`, starting from [[RunState.initial]]. */
  def run(spec: AgentSpec, observations: Iterable[Observation]): Trace =
    observations.foldLeft(Trace(RunState.initial, Vector.empty, Vector.empty)) { (trace, obs) =>
      val t = transition(spec, trace.state, obs)
      Trace(t.state, trace.commands ++ t.commands, trace.events ++ t.events)
    }

  // ---- non-terminal phases ----

  private def active(spec: AgentSpec, state: RunState, phase: Phase, obs: Observation): Transition =
    (phase, obs) match
      case (_, Observation.DeadlineReached) =>
        finish(state, Outcome.Stopped(StopReason.BudgetExhausted(BudgetLimit.WallTime)))

      case (_, Observation.CancelRequested(source)) =>
        finish(state, Outcome.Cancelled(source))

      case (_, Observation.ToolFinished(cmd, outcome)) if awaitingSettlement(state, cmd).isDefined =>
        val call = awaitingSettlement(state, cmd).get
        Transition(
          state.copy(lateSettlements = state.lateSettlements :+ LateSettlement(cmd, call, outcome)),
          Vector.empty,
          Vector(RunEvent.ToolSettledLate(cmd, call, outcome))
        )

      case (Phase.NotStarted, Observation.Started(input)) =>
        start(spec, state, input)

      case (p: Phase.AwaitingModel, Observation.ModelChunkReceived(cmd, chunk)) if cmd == p.command =>
        val event = chunk match
          case ModelChunk.Text(delta) => RunEvent.TextDelta(cmd, delta)
          case ModelChunk.ToolCallChunk(call) => RunEvent.ToolCallReceived(cmd, call)
        Transition(state.copy(phase = p.copy(partial = p.partial.append(chunk))), Vector.empty, Vector(event))

      case (p: Phase.AwaitingModel, Observation.ModelCompleted(cmd, usage)) if cmd == p.command =>
        modelCompleted(spec, state, p, usage)

      case (p: Phase.AwaitingModel, Observation.ModelFailed(cmd, error)) if cmd == p.command =>
        modelFailed(spec, state, p, error)

      case (p: Phase.AwaitingTools, Observation.ToolFinished(cmd, outcome)) if executing(p, cmd).isDefined =>
        toolFinished(spec, state, p, cmd, executing(p, cmd).get, outcome)

      case (phase, obs) =>
        finish(
          state,
          Outcome.Failed(RunError.ProtocolViolation(s"${name(obs)} is not valid while ${name(phase)}"))
        )

  private def start(spec: AgentSpec, state: RunState, input: Vector[Message]): Transition =
    val started = RunEvent.RunStarted(input.size)
    invalidInput(input) match
      case Some(problem) =>
        prependEvent(started, finish(state, Outcome.Failed(RunError.InvalidInput(problem))))
      case None =>
        val used = input.collect { case Message.Assistant(_, calls) => calls.map(_.id) }.flatten.toSet
        val seeded = state.copy(transcript = input, executedCallIds = used)
        prependEvent(started, callModel(spec, seeded, attempt = 1, newStep = true))

  /** The conversation must be non-empty, and every tool result must answer a tool call made earlier in it. */
  private def invalidInput(input: Vector[Message]): Option[String] =
    def answersEarlierCall(id: CallId, before: Vector[Message]): Boolean = before.exists {
      case Message.Assistant(_, calls) => calls.exists(_.id == id)
      case _ => false
    }
    if input.isEmpty then Some("the conversation is empty")
    else
      input.zipWithIndex.collectFirst {
        case (Message.ToolResult(id, _, _), i) if !answersEarlierCall(id, input.take(i)) =>
          s"tool result for call '${id.value}' does not answer an earlier tool call"
      }

  private def callModel(spec: AgentSpec, state: RunState, attempt: Int, newStep: Boolean): Transition =
    val id = CommandId(state.nextCommandId)
    val step = if newStep then state.step + 1 else state.step
    val next = state.copy(
      phase = Phase.AwaitingModel(id, attempt, PartialReply.empty),
      step = step,
      modelCalls = state.modelCalls + 1,
      nextCommandId = state.nextCommandId + 1
    )
    val request = ModelRequest(spec.instructions, next.transcript, spec.tools)
    Transition(
      next,
      Vector(Command.CallModel(id, request, attempt)),
      Vector(RunEvent.ModelCallStarted(id, step, attempt))
    )

  private def modelCompleted(
      spec: AgentSpec,
      state: RunState,
      p: Phase.AwaitingModel,
      usage: Option[Usage]
  ): Transition =
    val report = usage.fold(UsageReport.Unreported)(UsageReport.Observed(_))
    val reply = Message.Assistant(p.partial.text, p.partial.toolCalls)
    val recorded = state.copy(
      transcript = state.transcript :+ reply,
      ledger = state.ledger :+ LedgerEntry(p.command, report)
    )
    val completed = RunEvent.ModelCallCompleted(p.command, report)
    if p.partial.toolCalls.isEmpty then
      prependEvent(completed, finish(recorded, Outcome.Succeeded(p.partial.text), inFlight = Vector.empty))
    else prependEvent(completed, startBatch(spec, recorded, p.partial.toolCalls))

  /**
   * Validates each requested call in the model's order. Valid calls are executed; the rest are answered with
   * an error without running anything.
   */
  private def startBatch(spec: AgentSpec, state: RunState, calls: Vector[ToolCall]): Transition =
    val init = (state, Vector.empty[BatchEntry], Vector.empty[Command], Vector.empty[RunEvent])
    val (next, batch, commands, events) = calls.foldLeft(init) { case ((s, batch, cmds, evs), call) =>
      rejection(spec, s, batch, call) match
        case Some(reason) =>
          (
            s,
            batch :+ BatchEntry.Answered(call, ToolResultContent.Error(reason)),
            cmds,
            evs :+ RunEvent.ToolCallRejected(call, reason)
          )
        case None =>
          val id = CommandId(s.nextCommandId)
          (
            s.copy(
              nextCommandId = s.nextCommandId + 1,
              toolCalls = s.toolCalls + 1,
              executedCallIds = s.executedCallIds + call.id
            ),
            batch :+ BatchEntry.Executing(id, call),
            cmds :+ Command.ExecuteTool(id, call),
            evs :+ RunEvent.ToolExecutionRequested(id, call)
          )
    }
    if commands.isEmpty then appendEvents(events, completeBatch(spec, next, batch))
    else Transition(next.copy(phase = Phase.AwaitingTools(batch)), commands, events)

  private def rejection(
      spec: AgentSpec,
      state: RunState,
      batch: Vector[BatchEntry],
      call: ToolCall
  ): Option[String] =
    if state.executedCallIds.contains(call.id) || batch.exists(_.call.id == call.id) then
      Some(s"duplicate tool call id '${call.id.value}'; the call was not executed")
    else if spec.tool(call.name).isEmpty then
      Some(s"unknown tool '${call.name.value}'; the call was not executed")
    else None

  private def toolFinished(
      spec: AgentSpec,
      state: RunState,
      p: Phase.AwaitingTools,
      cmd: CommandId,
      call: ToolCall,
      outcome: ToolOutcome
  ): Transition =
    val finished = RunEvent.ToolFinished(cmd, call, outcome)
    val effect = spec.tool(call.name).fold(ToolEffect.SideEffecting)(_.effect)
    outcome match
      case ToolOutcome.Unknown(reason) if effect == ToolEffect.SideEffecting =>
        val recorded =
          state.copy(unknownOutcomes = state.unknownOutcomes :+ UnknownOutcome(cmd, call, reason))
        val stillRunning = inFlightOf(p).filterNot(_.command == cmd)
        val outcome = Outcome.Stopped(StopReason.UnknownSideEffect(call, reason))
        prependEvent(finished, finish(recorded, outcome, stillRunning))
      case _ =>
        val content = outcome match
          case ToolOutcome.Succeeded(output) => ToolResultContent.Output(output)
          case ToolOutcome.Failed(message) => ToolResultContent.Error(message)
          case ToolOutcome.Unknown(reason) => ToolResultContent.OutcomeUnknown(reason)
        val unknowns = outcome match
          case ToolOutcome.Unknown(reason) => state.unknownOutcomes :+ UnknownOutcome(cmd, call, reason)
          case _ => state.unknownOutcomes
        val batch = p.batch.map(e => if isExecuting(cmd)(e) then BatchEntry.Answered(call, content) else e)
        val recorded = state.copy(phase = Phase.AwaitingTools(batch), unknownOutcomes = unknowns)
        if batch.exists(_.isInstanceOf[BatchEntry.Executing]) then
          Transition(recorded, Vector.empty, Vector(finished))
        else prependEvent(finished, completeBatch(spec, recorded, batch))

  /** Writes the batch's results to the transcript in the model's call order, then asks the model again. */
  private def completeBatch(spec: AgentSpec, state: RunState, batch: Vector[BatchEntry]): Transition =
    val results = batch.collect { case BatchEntry.Answered(call, content) =>
      Message.ToolResult(call.id, call.name, content)
    }
    callModel(spec, state.copy(transcript = state.transcript ++ results), attempt = 1, newStep = true)

  private def modelFailed(
      spec: AgentSpec,
      state: RunState,
      p: Phase.AwaitingModel,
      error: ModelError
  ): Transition =
    val willRetry = error.retryable && p.attempt < spec.retry.maxAttemptsPerCall
    val recorded = state.copy(ledger = state.ledger :+ LedgerEntry(p.command, UsageReport.Unreported))
    val failed = RunEvent.ModelCallFailed(p.command, error, willRetry)
    if willRetry then prependEvent(failed, callModel(spec, recorded, p.attempt + 1, newStep = false))
    else
      val outcome = Outcome.Failed(RunError.ModelFailure(error, p.attempt))
      prependEvent(failed, finish(recorded, outcome, inFlight = Vector.empty))

  // ---- finishing and the terminal phase ----

  /** Enters `Finished`, aborting whatever the current phase is waiting for. */
  private def finish(state: RunState, outcome: Outcome): Transition =
    finish(state, outcome, inFlightOf(state.phase))

  /**
   * Enters `Finished`, aborting exactly `inFlight`. The only place `RunFinished` is emitted.
   *
   * Callers that have just answered the work they were waiting for pass only what is still outstanding, so a
   * completed call is never aborted. An aborted model call gets an `Unreported` ledger entry.
   */
  private def finish(state: RunState, outcome: Outcome, inFlight: Vector[InFlight]): Transition =
    val aborted = inFlight.collect { case InFlight.ModelCall(cmd) =>
      LedgerEntry(cmd, UsageReport.Unreported)
    }
    val ledger = state.ledger ++ aborted
    val next = state.copy(phase = Phase.Finished(outcome, inFlight), ledger = ledger)
    val abort = Option.when(inFlight.nonEmpty)(Command.Abort(inFlight.map(_.command))).toVector
    Transition(next, abort, Vector(RunEvent.RunFinished(outcome)))

  /**
   * Terminal is absorbing: no commands and no events. The first real outcome of aborted or unknown tool work
   * is still recorded, so an unknown side effect can become known.
   */
  private def absorb(state: RunState, finished: Phase.Finished, obs: Observation): Transition =
    obs match
      case Observation.ToolFinished(cmd, outcome) =>
        val aborted = finished.unresolved.collectFirst { case InFlight.ToolExecution(`cmd`, call) => call }
        aborted.orElse(awaitingSettlement(state, cmd)) match
          case Some(call) if !state.lateSettlements.exists(_.command == cmd) =>
            Transition(
              state.copy(lateSettlements = state.lateSettlements :+ LateSettlement(cmd, call, outcome)),
              Vector.empty,
              Vector.empty
            )
          case _ => Transition(state, Vector.empty, Vector.empty)
      case _ => Transition(state, Vector.empty, Vector.empty)

  // ---- helpers ----

  /** A tool reported as unknown and not yet settled. */
  private def awaitingSettlement(state: RunState, cmd: CommandId): Option[ToolCall] =
    state.unknownOutcomes
      .find(_.command == cmd)
      .filterNot(_ => state.lateSettlements.exists(_.command == cmd))
      .map(_.call)

  private def executing(p: Phase.AwaitingTools, cmd: CommandId): Option[ToolCall] =
    p.batch.collectFirst { case BatchEntry.Executing(`cmd`, call) => call }

  private def isExecuting(cmd: CommandId)(e: BatchEntry): Boolean = e match
    case BatchEntry.Executing(c, _) => c == cmd
    case _ => false

  private def inFlightOf(phase: Phase): Vector[InFlight] = phase match
    case Phase.AwaitingModel(cmd, _, _) => Vector(InFlight.ModelCall(cmd))
    case Phase.AwaitingTools(batch) =>
      batch.collect { case BatchEntry.Executing(cmd, call) => InFlight.ToolExecution(cmd, call) }
    case _ => Vector.empty

  private def prependEvent(event: RunEvent, t: Transition): Transition = t.copy(events = event +: t.events)

  private def appendEvents(events: Vector[RunEvent], t: Transition): Transition =
    t.copy(events = events ++ t.events)

  private def name(value: Any): String = value.toString.takeWhile(_ != '(')
