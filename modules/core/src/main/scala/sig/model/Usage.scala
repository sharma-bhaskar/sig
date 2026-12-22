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

import io.circe.derivation.ConfiguredCodec
import JsonConfig.given

/** Token counts for one model call. */
final case class Usage(inputTokens: Long, outputTokens: Long) derives ConfiguredCodec, CanEqual:
  def total: Long = inputTokens + outputTokens

/**
 * Where a usage figure came from (ADR-0006). The two are never mixed or silently converted: an estimate stays
 * marked as one even after it is counted against a budget.
 */
enum UsageReport derives ConfiguredCodec, CanEqual:
  /** Reported by the provider after the call. */
  case Observed(usage: Usage)

  /**
   * Computed by Sig because the provider reported nothing: the call was cancelled, failed, or the provider
   * omits usage. Counted against token budgets like an observed figure, so missing reports cannot hide
   * spending.
   */
  case Estimated(usage: Usage)

  /** The figure counted against budgets, whatever its source. */
  def counted: Usage = this match
    case Observed(u) => u
    case Estimated(u) => u

/** One model call's usage in the run's ledger. */
final case class LedgerEntry(command: CommandId, report: UsageReport) derives ConfiguredCodec, CanEqual
