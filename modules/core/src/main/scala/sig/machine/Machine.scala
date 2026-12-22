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
final case class Trace(state: RunState, commands: Vector[Command], events: Vector[RunEvent]) derives CanEqual

/**
 * The pure agent state machine (ADR-0002).
 *
 * `transition` is total and deterministic: it never throws, reads no clock and performs no effects. Anything
 * that does not fit the current state finishes the run with [[RunError.ProtocolViolation]].
 */
object Machine:

  def transition(spec: AgentSpec, state: RunState, obs: Observation): Transition =
    state.phase match
      case _: Phase.Finished => afterFinish(state, obs)
      case phase => active(spec, state, phase, obs)

  /** Folds `transition` over `observations`, starting from [[RunState.initial]]. */
  def run(spec: AgentSpec, observations: Iterable[Observation]): Trace =
    observations.foldLeft(Trace(RunState.initial, Vector.empty, Vector.empty)) { (trace, obs) =>
      val t = transition(spec, trace.state, obs)
      Trace(t.state, trace.commands ++ t.commands, trace.events ++ t.events)
    }

  // ---- non-terminal phases ----

  /** Matches a command id and yields what `find` knows about it. */
  private final class Lookup[A](find: CommandId => Option[A]):
    def unapply(cmd: CommandId): Option[(CommandId, A)] = find(cmd).map(cmd -> _)

  private def batchOf(phase: Phase): Option[Phase.AwaitingTools] = phase match
    case p: Phase.AwaitingTools => Some(p)
    case _ => None

  private def active(spec: AgentSpec, state: RunState, phase: Phase, obs: Observation): Transition =
    // A requested tool not yet started; a started tool; an abandoned execution; a running execution.
    val requested = Lookup(cmd => batchOf(phase).flatMap(notYetStarted(_, cmd)))
    val started = Lookup(cmd => batchOf(phase).flatMap(startedTool(_, cmd)))
    val abandoned = Lookup(cmd => execution(state, cmd).filter(_.isAbandoned))
    val running = Lookup(cmd => execution(state, cmd).filter(_.status == ExecutionStatus.Running))
    (phase, obs) match
      case (_, Observation.DeadlineReached) =>
        finish(spec, state, Outcome.Stopped(StopReason.BudgetExhausted(BudgetLimit.WallTime)))

      case (_, Observation.CancelRequested(source)) =>
        finish(spec, state, Outcome.Cancelled(source))

      // An abandoned tool has stopped: its slot is free, and a known outcome settles it late.
      case (phase, Observation.ToolFinished(abandoned(cmd, e), outcome)) =>
        val recorded = terminate(state, cmd, outcome)
        val event = RunEvent.ToolTerminated(cmd, e.call, outcome)
        phase match
          case Phase.AwaitingTools(batch) => prependEvent(event, settleBatch(spec, recorded, batch))
          case _ => Transition(recorded, Vector.empty, Vector(event))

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

      case (p: Phase.AwaitingTools, Observation.ToolStarted(requested(cmd, call))) =>
        val batch = p.batch.map {
          case BatchEntry.Executing(`cmd`, c, false) => BatchEntry.Executing(cmd, c, started = true)
          case e => e
        }
        val running = Execution(cmd, call, effectOf(spec, call), ExecutionStatus.Running)
        Transition(
          state.copy(phase = Phase.AwaitingTools(batch), executions = state.executions :+ running),
          Vector.empty,
          Vector(RunEvent.ToolExecutionStarted(cmd, call))
        )

      case (p: Phase.AwaitingTools, Observation.ToolTimedOut(started(cmd @ running(_, _), call))) =>
        Transition(
          withStatus(state, cmd, ExecutionStatus.CancelRequested(UnknownReason.TimedOut)),
          Vector.empty,
          Vector(RunEvent.ToolCancellationRequested(cmd, call, UnknownReason.TimedOut))
        )

      case (p: Phase.AwaitingTools, Observation.ToolAbandoned(started(cmd, call))) =>
        execution(state, cmd).map(_.status) match
          case Some(ExecutionStatus.CancelRequested(reason)) =>
            val recorded = withStatus(state, cmd, ExecutionStatus.Abandoned(reason))
            val outcome = ToolOutcome.Unknown(UnknownReason.Abandoned)
            outcomeOf(spec, recorded, p, cmd, call, outcome, RunEvent.ToolAbandoned(cmd, call))
          case _ =>
            finish(
              spec,
              state,
              Outcome.Failed(RunError.ProtocolViolation("ToolAbandoned before any cancellation"))
            )

      case (p: Phase.AwaitingTools, Observation.ToolPreparationFailed(requested(cmd, call), reason)) =>
        val batch = p.batch.map {
          case BatchEntry.Executing(`cmd`, c, false) =>
            BatchEntry.Answered(c, ToolResultContent.Error(reason))
          case e => e
        }
        val failed = RunEvent.ToolPreparationFailed(cmd, call, reason)
        prependEvent(failed, settleBatch(spec, state.copy(phase = Phase.AwaitingTools(batch)), batch))

      // Only a started tool can finish: anything else is an impossible execution transition.
      case (p: Phase.AwaitingTools, Observation.ToolFinished(started(cmd, call), outcome)) =>
        val recorded = terminate(state, cmd, outcome)
        outcomeOf(spec, recorded, p, cmd, call, outcome, RunEvent.ToolFinished(cmd, call, outcome))

      case (phase, Observation.ApprovalDecided(cmd, call, decision)) =>
        approvalResolved(spec, state, phase, cmd, call, ApprovalResult.Decided(decision))

      case (phase, Observation.ApprovalUnavailable(cmd, call, reason)) =>
        approvalResolved(spec, state, phase, cmd, call, ApprovalResult.Unavailable(reason))

      case (phase, obs) =>
        val detail = s"${name(obs)} is not valid while ${name(phase)}"
        finish(spec, state, Outcome.Failed(RunError.ProtocolViolation(detail)))

  private def start(spec: AgentSpec, state: RunState, input: Vector[Message]): Transition =
    val started = RunEvent.RunStarted(input.size)
    invalidInput(input) match
      case Some(problem) =>
        prependEvent(started, finish(spec, state, Outcome.Failed(RunError.InvalidInput(problem))))
      case None =>
        val known = input.collect { case Message.Assistant(_, calls) => calls.map(_.id) }.flatten.toSet
        prependEvent(
          started,
          callModel(spec, state.copy(transcript = input, knownCallIds = known), 1, newStep = true)
        )

  /**
   * The conversation must be non-empty, its tool call ids unambiguous (non-empty and unique), and every tool
   * result must answer a tool call made earlier in it.
   */
  /**
   * The input must be a conversation Sig could have produced: every tool call answered immediately after its
   * assistant message, once, in call order, under the call's tool name; no other tool results.
   */
  private def invalidInput(input: Vector[Message]): Option[String] =
    val callIds = input.collect { case Message.Assistant(_, calls) => calls.map(_.id) }.flatten
    def answers(calls: Vector[ToolCall], after: Vector[Message]): Option[String] =
      calls.zipWithIndex.iterator
        .map((call, k) =>
          after.lift(k) match
            case Some(Message.ToolResult(id, name, _)) if id == call.id && name == call.name => None
            case Some(_: Message.ToolResult) =>
              Some(
                s"tool call '${call.id.value}' must be answered next, in call order, under '${call.name.value}'"
              )
            case _ => Some(s"tool call '${call.id.value}' has no result")
        )
        .collectFirst { case Some(problem) => problem }
    def check(rest: Vector[Message]): Option[String] = rest match
      case Message.Assistant(_, calls) +: tail if calls.nonEmpty =>
        answers(calls, tail).orElse(check(tail.drop(calls.size)))
      case Message.ToolResult(id, _, _) +: _ =>
        Some(s"tool result for call '${id.value}' does not answer an earlier tool call")
      case _ +: tail => check(tail)
      case _ => None
    if input.isEmpty then Some("the conversation is empty")
    else if callIds.exists(_.value.isEmpty) then Some("a tool call in the conversation has an empty id")
    else
      callIds.groupBy(identity).collectFirst { case (id, uses) if uses.size > 1 => id } match
        case Some(id) => Some(s"tool call id '${id.value}' is used more than once in the conversation")
        case None => check(input)

  /**
   * Issues the next model call, unless a budget forbids it (ADR-0006). Every call counts against
   * `maxModelCalls`, retries included. With a token limit, the call is issued only if the tokens counted so
   * far plus the estimate of this request leave room for at least one output token, and its output is capped
   * at that room. Callers have nothing in flight when they call this.
   */
  private def callModel(spec: AgentSpec, state: RunState, attempt: Int, newStep: Boolean): Transition =
    val budget = spec.budget
    val request = ModelRequest(spec.instructions, state.transcript, spec.tools)
    val inputEstimate = TokenEstimate.ofRequest(request)
    val room = budget.maxTotalTokens.map(_ - state.tokensCounted - inputEstimate)
    if state.modelCalls >= budget.maxModelCalls then exhausted(spec, state, BudgetLimit.ModelCalls)
    else if room.exists(_ < 1) then exhausted(spec, state, BudgetLimit.TotalTokens)
    else
      val cap = (room, budget.maxOutputTokensPerCall) match
        case (Some(r), Some(per)) => Some(math.min(r, per.toLong).toInt)
        case (Some(r), None) => Some(math.min(r, Int.MaxValue.toLong).toInt)
        case (None, per) => per
      val id = CommandId(state.nextCommandId)
      val step = if newStep then state.step + 1 else state.step
      val next = state.copy(
        phase = Phase.AwaitingModel(id, attempt, inputEstimate, PartialReply.empty),
        step = step,
        modelCalls = state.modelCalls + 1,
        nextCommandId = state.nextCommandId + 1
      )
      Transition(
        next,
        Vector(Command.CallModel(id, request, attempt, cap)),
        Vector(RunEvent.ModelCallRequested(id, step, attempt))
      )

  private def exhausted(spec: AgentSpec, state: RunState, limit: BudgetLimit): Transition =
    exhaustedBy(spec, state, StopReason.BudgetExhausted(limit))

  /** Stops with nothing in flight: used before any command for the next step or batch is issued. */
  private def exhaustedBy(spec: AgentSpec, state: RunState, reason: StopReason): Transition =
    finish(spec, state, Outcome.Stopped(reason), Vector.empty)

  private def modelCompleted(
      spec: AgentSpec,
      state: RunState,
      p: Phase.AwaitingModel,
      usage: Option[Usage]
  ): Transition =
    val report = usage.fold(estimate(p))(UsageReport.Observed(_))
    val recorded = state.copy(ledger = state.ledger :+ LedgerEntry(p.command, report))
    val completed = RunEvent.ModelCallCompleted(p.command, report)
    val calls = p.partial.toolCalls
    ambiguity(calls, state.knownCallIds) match
      case Some(reason) =>
        // Nothing from this reply enters the transcript, and none of its tool calls run.
        val rejected = retryOrFail(spec, recorded, p, RunError.InvalidModelReply(reason, p.attempt), true) {
          retrying => RunEvent.ModelReplyRejected(p.command, reason, retrying)
        }
        prependEvent(completed, rejected)
      case None =>
        val withReply = recorded.copy(
          transcript = recorded.transcript :+ Message.Assistant(p.partial.text, calls),
          knownCallIds = recorded.knownCallIds ++ calls.map(_.id)
        )
        if calls.isEmpty then
          prependEvent(completed, finish(spec, withReply, Outcome.Succeeded(p.partial.text), Vector.empty))
        else prependEvent(completed, startBatch(spec, withReply, calls))

  /**
   * A reply is ambiguous if a provider could not reliably match tool results to its calls: an empty call id,
   * an id repeated within the reply, or an id already used earlier in the conversation.
   */
  private def ambiguity(calls: Vector[ToolCall], known: Set[CallId]): Option[String] =
    val ids = calls.map(_.id)
    ids
      .collectFirst {
        case id if id.value.isEmpty => "a tool call has an empty id"
        case id if known.contains(id) => s"tool call id '${id.value}' was already used in this conversation"
      }
      .orElse(
        ids
          .diff(ids.distinct)
          .headOption
          .map(id => s"tool call id '${id.value}' appears more than once in one reply")
      )

  private def modelFailed(
      spec: AgentSpec,
      state: RunState,
      p: Phase.AwaitingModel,
      error: ModelError
  ): Transition =
    val recorded = state.copy(ledger = state.ledger :+ LedgerEntry(p.command, estimate(p)))
    retryOrFail(spec, recorded, p, RunError.ModelFailure(error, p.attempt), error.retryable)(retrying =>
      RunEvent.ModelCallFailed(p.command, error, retrying)
    )

  /** Retries the step when the policy allows; otherwise fails with `error`. `event` learns which happened. */
  private def retryOrFail(
      spec: AgentSpec,
      state: RunState,
      p: Phase.AwaitingModel,
      error: RunError,
      retryable: Boolean
  )(event: Boolean => RunEvent): Transition =
    if retryable && p.attempt < spec.retry.maxAttemptsPerCall then
      val t = callModel(spec, state, p.attempt + 1, newStep = false)
      prependEvent(event(t.commands.exists { case _: Command.CallModel => true; case _ => false }), t)
    else prependEvent(event(false), finish(spec, state, Outcome.Failed(error), Vector.empty))

  /**
   * Decides what happens to each requested call, in the model's order (ADR-0013):
   *
   *   - unknown tool: answered with an error, never run;
   *   - policy `Deny`: denied, never run;
   *   - policy `RequireApproval`: `RequestApproval`; runs only after an approval of this exact call;
   *   - policy `Auto`: `ExecuteTool` now.
   *
   * Then, before any command is issued: if a call is denied and the denial policy is to halt, the run stops
   * and nothing from the batch starts. The tool budget is all or nothing per batch: if the calls that may run
   * (auto and approval-required) exceed what remains of `maxToolCalls`, none of them runs and the run stops.
   * The model planned the batch as a whole, and running part of it would leave effects the model never sees.
   */
  private def startBatch(spec: AgentSpec, state: RunState, calls: Vector[ToolCall]): Transition =
    val policies = calls.map(c => c -> spec.tool(c.name).map(_.policy))
    val denied = policies.collect { case (c, Some(ToolPolicy.Deny)) => c }
    val runnable = policies.count {
      case (_, Some(ToolPolicy.Auto | ToolPolicy.RequireApproval)) => true
      case _ => false
    }
    if spec.onDenial == DenialPolicy.Halt && denied.nonEmpty then
      val events = denied.map(c => RunEvent.ToolDenied(c, deniedByPolicy(c)))
      val stop = StopReason.ToolDenied(denied.head, deniedByPolicy(denied.head))
      appendEvents(events, exhaustedBy(spec, state, stop))
    else if runnable > spec.budget.maxToolCalls - state.toolCalls then
      exhausted(spec, state, BudgetLimit.ToolCalls)
    else runBatch(spec, state, policies)

  private def unknownTool(call: ToolCall): String =
    s"unknown tool '${call.name.value}'; the call was not executed"

  private def deniedByPolicy(call: ToolCall): String =
    s"tool '${call.name.value}' is not allowed to run (policy: deny)"

  private def runBatch(
      spec: AgentSpec,
      state: RunState,
      calls: Vector[(ToolCall, Option[ToolPolicy])]
  ): Transition =
    val init = (state, Vector.empty[BatchEntry], Vector.empty[Command], Vector.empty[RunEvent])
    val (next, batch, commands, events) = calls.foldLeft(init) {
      case ((s, batch, cmds, evs), (call, policy)) =>
        val id = CommandId(s.nextCommandId)
        policy match
          case None =>
            val reason = unknownTool(call)
            (
              s,
              batch :+ BatchEntry.Answered(call, ToolResultContent.Error(reason)),
              cmds,
              evs :+ RunEvent.ToolCallRejected(call, reason)
            )
          case Some(ToolPolicy.Deny) =>
            val reason = deniedByPolicy(call)
            (
              s,
              batch :+ BatchEntry.Answered(call, ToolResultContent.Denied(reason)),
              cmds,
              evs :+ RunEvent.ToolDenied(call, reason)
            )
          case Some(ToolPolicy.RequireApproval) =>
            (
              s.copy(nextCommandId = s.nextCommandId + 1),
              batch :+ BatchEntry.AwaitingApproval(id, call),
              cmds :+ Command.RequestApproval(id, call),
              evs :+ RunEvent.ApprovalRequested(id, call)
            )
          // Issued now, in call order, while a slot is free; otherwise queued for the next free slot.
          case Some(ToolPolicy.Auto)
              if executingIn(batch) + s.abandonedRunning.size <
                spec.budget.maxConcurrentTools =>
            (
              s.copy(nextCommandId = s.nextCommandId + 1, toolCalls = s.toolCalls + 1),
              batch :+ BatchEntry.Executing(id, call, started = false),
              cmds :+ Command.ExecuteTool(id, call),
              evs :+ RunEvent.ToolExecutionRequested(id, call)
            )
          case Some(ToolPolicy.Auto) =>
            (s, batch :+ BatchEntry.Queued(call), cmds, evs)
    }
    val settled = settleBatch(spec, next.copy(phase = Phase.AwaitingTools(batch)), batch)
    settled.copy(commands = commands ++ settled.commands, events = events ++ settled.events)

  /**
   * Applies an approval resolution (a decision, or the infrastructure's failure to produce one) if it answers
   * a pending `RequestApproval` with the exact call it named. Anything else is ignored with an
   * `ApprovalIgnored` event and authorizes nothing: an unknown command, a request already resolved (duplicate
   * or conflicting), or a different call. The first applied resolution for a request is final. Only
   * `Decided(Approved)` lets the call run; a denial and an unavailable approval are both refusals, recorded
   * differently.
   */
  private def approvalResolved(
      spec: AgentSpec,
      state: RunState,
      phase: Phase,
      cmd: CommandId,
      call: ToolCall,
      result: ApprovalResult
  ): Transition =
    val pending = phase match
      case p: Phase.AwaitingTools =>
        p.batch.collectFirst { case BatchEntry.AwaitingApproval(`cmd`, c) => (p, c) }
      case _ => None
    pending match
      case Some((p, requested)) if requested == call =>
        val recorded = state.copy(approvals = state.approvals :+ ApprovalRecord(cmd, call, result))
        refusalOf(result, cmd, call) match
          case None =>
            val batch = p.batch.map {
              case BatchEntry.AwaitingApproval(`cmd`, c) => BatchEntry.Queued(c)
              case e => e
            }
            prependEvent(
              RunEvent.ApprovalGranted(cmd, call),
              settleBatch(spec, recorded.copy(phase = Phase.AwaitingTools(batch)), batch)
            )
          case Some(Refusal(event, content, stop)) =>
            if spec.onDenial == DenialPolicy.Halt then
              val stillPending = inFlightOf(p).filterNot(_.command == cmd)
              prependEvent(event, finish(spec, recorded, Outcome.Stopped(stop), stillPending))
            else
              val batch = p.batch.map {
                case BatchEntry.AwaitingApproval(`cmd`, c) => BatchEntry.Answered(c, content)
                case e => e
              }
              prependEvent(event, settleBatch(spec, recorded.copy(phase = Phase.AwaitingTools(batch)), batch))
      case Some(_) =>
        ignoreApproval(state, cmd, "the decision names a different call than the one requested")
      case None if state.approvals.exists(_.command == cmd) =>
        ignoreApproval(state, cmd, "the request was already decided")
      case None =>
        ignoreApproval(state, cmd, "no approval request with this id is awaiting a decision")

  private def ignoreApproval(state: RunState, cmd: CommandId, reason: String): Transition =
    Transition(state, Vector.empty, Vector(RunEvent.ApprovalIgnored(cmd, reason)))

  /**
   * Continues the batch. First fills free execution slots: queued calls are sent for execution, in the
   * model's call order, while fewer than `maxConcurrentTools` are executing. A slot is held from
   * `ExecuteTool` until the tool's outcome (or preparation failure) is observed, which the interpreter
   * reports only once the operation is no longer running. Then waits while anything is queued, executing or
   * awaiting approval, and otherwise completes the batch. Expects `state.phase` to be `AwaitingTools(batch)`.
   */
  private def settleBatch(spec: AgentSpec, state: RunState, batch: Vector[BatchEntry]): Transition =
    // Abandoned executions from this or earlier batches still occupy slots until they terminate.
    val executing = executingIn(batch) + state.abandonedRunning.size
    val init = (state, Vector.empty[BatchEntry], Vector.empty[Command], Vector.empty[RunEvent], executing)
    val (next, filled, commands, events, _) = batch.foldLeft(init) {
      case ((s, b, cmds, evs, running), BatchEntry.Queued(call))
          if running < spec.budget.maxConcurrentTools =>
        val id = CommandId(s.nextCommandId)
        (
          s.copy(nextCommandId = s.nextCommandId + 1, toolCalls = s.toolCalls + 1),
          b :+ BatchEntry.Executing(id, call, started = false),
          cmds :+ Command.ExecuteTool(id, call),
          evs :+ RunEvent.ToolExecutionRequested(id, call),
          running + 1
        )
      case ((s, b, cmds, evs, running), entry) => (s, b :+ entry, cmds, evs, running)
    }
    val outstanding = filled.exists {
      case _: BatchEntry.Answered => false
      case _ => true
    }
    if outstanding then Transition(next.copy(phase = Phase.AwaitingTools(filled)), commands, events)
    else completeBatch(spec, next, filled)

  /**
   * Answers a started call with its outcome: the body's, or `Unknown(Abandoned)` when Sig stopped waiting.
   * `finished` is the event that reports it.
   */
  private def outcomeOf(
      spec: AgentSpec,
      state: RunState,
      p: Phase.AwaitingTools,
      cmd: CommandId,
      call: ToolCall,
      outcome: ToolOutcome,
      finished: RunEvent
  ): Transition =
    val tool = spec.tool(call.name)
    val effect = tool.fold(ToolEffect.SideEffecting)(_.effect)
    val onUnknown = tool.fold(UnknownOutcomePolicy.Halt)(_.onUnknown)
    outcome match
      case ToolOutcome.Unknown(reason) if onUnknown == UnknownOutcomePolicy.Halt =>
        val recorded =
          state.copy(unknownOutcomes = state.unknownOutcomes :+ UnknownOutcome(cmd, call, effect, reason))
        val stillRunning = inFlightOf(p).filterNot(_.command == cmd)
        val stop = Outcome.Stopped(StopReason.UnknownToolOutcome(call, effect, reason))
        prependEvent(finished, finish(spec, recorded, stop, stillRunning))
      case _ =>
        val (content, unknowns) = outcome match
          case ToolOutcome.Succeeded(output) => (ToolResultContent.Output(output), state.unknownOutcomes)
          case ToolOutcome.Failed(message) => (ToolResultContent.Error(message), state.unknownOutcomes)
          case ToolOutcome.Unknown(reason) =>
            (
              ToolResultContent.OutcomeUnknown(reason),
              state.unknownOutcomes :+ UnknownOutcome(cmd, call, effect, reason)
            )
        val batch = p.batch.map {
          case BatchEntry.Executing(`cmd`, c, _) => BatchEntry.Answered(c, content)
          case e => e
        }
        val recorded = state.copy(phase = Phase.AwaitingTools(batch), unknownOutcomes = unknowns)
        prependEvent(finished, settleBatch(spec, recorded, batch))

  /** Writes the batch's results to the transcript in the model's call order, then asks the model again. */
  private def completeBatch(spec: AgentSpec, state: RunState, batch: Vector[BatchEntry]): Transition =
    val results = batch.collect { case BatchEntry.Answered(call, content) =>
      Message.ToolResult(call.id, call.name, content)
    }
    callModel(spec, state.copy(transcript = state.transcript ++ results), attempt = 1, newStep = true)

  // ---- finishing, and accounting after the finish ----

  /** Enters `Finished`, aborting whatever the current phase is waiting for. */
  private def finish(spec: AgentSpec, state: RunState, outcome: Outcome): Transition =
    finish(spec, state, outcome, inFlightOf(state.phase))

  /**
   * Enters `Finished`, aborting exactly `inFlight`. The only place `RunFinished` is emitted.
   *
   * Callers that have just answered the work they were waiting for pass only what is still outstanding, so
   * completed work is never aborted. An aborted model call gets an `Estimated` ledger entry. An aborted tool
   * that had started becomes an unknown outcome: Sig cannot say whether its effect happened (ADR-0015). One
   * that never started is not unknown: its body never ran.
   */
  private def finish(
      spec: AgentSpec,
      state: RunState,
      outcome: Outcome,
      inFlight: Vector[InFlight]
  ): Transition =
    val abortedCalls = state.phase match
      case p: Phase.AwaitingModel if inFlight.contains(InFlight.ModelCall(p.command)) =>
        Vector(LedgerEntry(p.command, estimate(p)))
      case _ => Vector.empty
    val abortedTools = inFlight.collect { case InFlight.ToolExecution(cmd, call, true) =>
      UnknownOutcome(cmd, call, effectOf(spec, call), UnknownReason.AbortedInFlight)
    }
    val abortedIds = abortedTools.map(_.command).toSet
    val executions = state.executions.map {
      case e @ Execution(cmd, _, _, ExecutionStatus.Running) if abortedIds.contains(cmd) =>
        e.copy(status = ExecutionStatus.CancelRequested(UnknownReason.AbortedInFlight))
      case e => e
    }
    val next = state.copy(
      phase = Phase.Finished(outcome, inFlight),
      ledger = state.ledger ++ abortedCalls,
      unknownOutcomes = state.unknownOutcomes ++ abortedTools,
      executions = executions
    )
    val abort = Option.when(inFlight.nonEmpty)(Command.Abort(inFlight.map(_.command))).toVector
    Transition(next, abort, Vector(RunEvent.RunFinished(outcome)))

  /**
   * After the finish, the execution record is frozen: no commands, no events, same phase and outcome. Only
   * the execution accounting can still change: an execution whose cancellation was requested may be abandoned
   * or terminate, and an abandoned one may terminate; a known outcome of an unknown tool is recorded once as
   * a late settlement.
   */
  private def afterFinish(state: RunState, obs: Observation): Transition =
    val next = obs match
      case Observation.ToolAbandoned(cmd) =>
        execution(state, cmd).map(_.status) match
          case Some(ExecutionStatus.CancelRequested(reason)) =>
            withStatus(state, cmd, ExecutionStatus.Abandoned(reason))
          case _ => state
      case Observation.ToolFinished(cmd, outcome) if execution(state, cmd).exists(!_.isTerminated) =>
        terminate(state, cmd, outcome)
      case _ => state
    Transition(next, Vector.empty, Vector.empty)

  /**
   * Records that the body of `cmd` stopped. A known outcome (`Succeeded` or `Failed`) of a tool whose outcome
   * was unknown is also its late settlement; an unknown one (cancelled part-way) settles nothing.
   */
  private def terminate(state: RunState, cmd: CommandId, outcome: ToolOutcome): RunState =
    val terminated = withStatus(state, cmd, ExecutionStatus.Terminated(outcome))
    (outcome, pendingSettlement(state, cmd)) match
      case (_: ToolOutcome.Unknown, _) | (_, None) => terminated
      case (_, Some(call)) =>
        terminated.copy(lateSettlements = terminated.lateSettlements :+ LateSettlement(cmd, call, outcome))

  private def execution(state: RunState, cmd: CommandId): Option[Execution] =
    state.executions.find(_.command == cmd)

  private def withStatus(state: RunState, cmd: CommandId, status: ExecutionStatus): RunState =
    state.copy(executions =
      state.executions.map(e => if e.command == cmd then e.copy(status = status) else e)
    )

  /** An unknown tool outcome that has not settled yet. */
  private def pendingSettlement(state: RunState, cmd: CommandId): Option[ToolCall] =
    state.unknownOutcomes
      .find(_.command == cmd)
      .filterNot(_ => state.lateSettlements.exists(_.command == cmd))
      .map(_.call)

  // ---- helpers ----

  /** Usage for a call the provider reported nothing about: the request estimate plus what was received. */
  private def estimate(p: Phase.AwaitingModel): UsageReport =
    UsageReport.Estimated(Usage(p.inputEstimate, TokenEstimate.ofReply(p.partial)))

  private def effectOf(spec: AgentSpec, call: ToolCall): ToolEffect =
    spec.tool(call.name).fold(ToolEffect.SideEffecting)(_.effect)

  private def inFlightOf(phase: Phase): Vector[InFlight] = phase match
    case Phase.AwaitingModel(cmd, _, _, _) => Vector(InFlight.ModelCall(cmd))
    case Phase.AwaitingTools(batch) =>
      batch.collect {
        case BatchEntry.Executing(cmd, call, started) => InFlight.ToolExecution(cmd, call, started)
        case BatchEntry.AwaitingApproval(cmd, call) => InFlight.Approval(cmd, call)
      }
    case _ => Vector.empty

  private def notYetStarted(p: Phase.AwaitingTools, cmd: CommandId): Option[ToolCall] =
    p.batch.collectFirst { case BatchEntry.Executing(`cmd`, call, false) => call }

  private def startedTool(p: Phase.AwaitingTools, cmd: CommandId): Option[ToolCall] =
    p.batch.collectFirst { case BatchEntry.Executing(`cmd`, call, true) => call }

  private def prependEvent(event: RunEvent, t: Transition): Transition = t.copy(events = event +: t.events)

  private def appendEvents(events: Vector[RunEvent], t: Transition): Transition =
    t.copy(events = events ++ t.events)

  /** How a call that may not run is recorded, answered and, under the halt policy, stopped on. */
  private final case class Refusal(event: RunEvent, content: ToolResultContent, stop: StopReason)

  /** `None` for an approval: only a refusal has anything to record. */
  private def refusalOf(result: ApprovalResult, cmd: CommandId, call: ToolCall): Option[Refusal] =
    result match
      case ApprovalResult.Decided(ApprovalDecision.Approved) => None
      case ApprovalResult.Decided(ApprovalDecision.Denied(reason)) =>
        Some(
          Refusal(
            RunEvent.ToolDenied(call, reason),
            ToolResultContent.Denied(reason),
            StopReason.ToolDenied(call, reason)
          )
        )
      case ApprovalResult.Unavailable(reason) =>
        Some(
          Refusal(
            RunEvent.ApprovalUnavailable(cmd, call, reason),
            ToolResultContent.ApprovalUnavailable(reason),
            StopReason.ApprovalUnavailable(call, reason)
          )
        )

  private def executingIn(batch: Vector[BatchEntry]): Int =
    batch.count { case _: BatchEntry.Executing => true; case _ => false }

  /** The case name of an observation or phase, for protocol-violation messages. */
  private def name(value: Observation | Phase): String = value.productPrefix
