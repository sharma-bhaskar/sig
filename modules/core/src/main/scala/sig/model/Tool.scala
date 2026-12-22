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

package sig.model

import io.circe.Json
import io.circe.derivation.ConfiguredCodec
import JsonConfig.given

/** Whether a tool changes anything outside the run. Decides the safe defaults for its other policies. */
enum ToolEffect derives ConfiguredCodec, CanEqual:
  case ReadOnly, SideEffecting

/** How a tool responds to cancellation (ADR-0005). Used by the interpreter from increment 8. */
enum CancellationMode derives ConfiguredCodec, CanEqual:
  /** Cancel and wait up to the grace period; then stop waiting and report the outcome as unknown. */
  case Cooperative

  /** Never start after cancellation is requested; if running, wait for it to finish. */
  case Uninterruptible

/** What the run does when a tool's outcome is unknown (ADR-0015). */
enum UnknownOutcomePolicy derives ConfiguredCodec, CanEqual:
  /** Tell the model the outcome is unknown, as a structured result, and continue. Read-only tools only. */
  case ReportToModel

  /** Stop the run. Required for side-effecting tools. */
  case Halt

/**
 * Whether a tool may run when the model asks for it (ADR-0013). Checked by the machine before any command for
 * the call is issued.
 */
enum ToolPolicy derives ConfiguredCodec, CanEqual:
  /** Run as soon as the model asks. */
  case Auto

  /** Ask an approver first; run only after an approval for this exact call. */
  case RequireApproval

  /** Never run. The call is denied without asking anyone. */
  case Deny

/**
 * The static description of a tool, as the machine and the model see it. The executable body lives in the
 * interpreter layer. Build with [[ToolSpec.readOnly]] or [[ToolSpec.sideEffecting]] to get safe defaults.
 */
final case class ToolSpec(
    name: ToolName,
    description: String,
    inputSchema: Json,
    effect: ToolEffect,
    cancellation: CancellationMode,
    onUnknown: UnknownOutcomePolicy,
    policy: ToolPolicy
) derives ConfiguredCodec,
      CanEqual

object ToolSpec:
  /** Defaults: runs automatically; cooperative cancellation; an unknown outcome is reported to the model. */
  def readOnly(name: ToolName, description: String, inputSchema: Json): ToolSpec =
    ToolSpec(
      name,
      description,
      inputSchema,
      ToolEffect.ReadOnly,
      CancellationMode.Cooperative,
      UnknownOutcomePolicy.ReportToModel,
      ToolPolicy.Auto
    )

  /** Defaults: requires approval; cooperative cancellation; an unknown outcome halts the run. */
  def sideEffecting(name: ToolName, description: String, inputSchema: Json): ToolSpec =
    ToolSpec(
      name,
      description,
      inputSchema,
      ToolEffect.SideEffecting,
      CancellationMode.Cooperative,
      UnknownOutcomePolicy.Halt,
      ToolPolicy.RequireApproval
    )

/**
 * Why Sig does not know a tool's outcome. In every case the effect may or may not have happened, and Sig
 * never repeats the call to find out (ADR-0015).
 */
enum UnknownReason derives ConfiguredCodec, CanEqual:
  /**
   * The per-tool timeout elapsed, Sig asked the body to stop, and it stopped within the grace period without
   * an outcome of its own. A body that does not stop in time is `Abandoned`.
   */
  case TimedOut

  /**
   * Sig asked the body to stop and stopped waiting after the grace period. The body is presumed still
   * running: it keeps its concurrency slot and runtime permit, and its eventual termination is recorded.
   */
  case Abandoned

  /** The run finished (cancelled, deadline, failure) while the tool was in flight, and Sig aborted it. */
  case AbortedInFlight

  /**
   * The tool body raised an unexpected error part-way through. The interpreter reports a side-effecting
   * tool's unexpected error this way rather than as [[ToolOutcome.Failed]], because the effect may have been
   * applied.
   */
  case FailedDuringExecution

/** The result of executing a tool, as observed by the interpreter. */
enum ToolOutcome derives ConfiguredCodec, CanEqual:
  case Succeeded(output: Json)

  /**
   * A known failure with no effect applied: the tool declared it failed cleanly. Arguments that fail to
   * decode are not an execution outcome (the body never ran): that is a `ToolPreparationFailed` observation.
   * Anything less certain is [[ToolOutcome.Unknown]].
   */
  case Failed(message: String)

  /** See [[UnknownReason]]. Never retried automatically (ADR-0015). */
  case Unknown(reason: UnknownReason)
