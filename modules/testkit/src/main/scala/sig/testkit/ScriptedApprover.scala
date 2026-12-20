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

package sig.testkit

import cats.effect.{Concurrent, Ref}
import cats.effect.std.Queue
import cats.syntax.all.*
import sig.machine.ApprovalDecision
import sig.runtime.*

/**
 * An offline `sig.runtime.Approver` that answers requests with scripted decisions, in order, and records
 * every request.
 *
 * When no decision is left, a request waits until the test supplies one with `answer`. That makes "the run is
 * waiting for approval" a state a test can reach and hold deterministically, for example to cancel it there.
 */
final class ScriptedApprover[F[_]: Concurrent] private (
    decisions: Queue[F, ApprovalDecision],
    received: Ref[F, Vector[ApprovalRequest]]
) extends Approver[F]:

  def decide(request: ApprovalRequest): F[ApprovalDecision] =
    received.update(_ :+ request) *> decisions.take

  /** Supplies the decision for the next request (or for one already waiting). */
  def answer(decision: ApprovalDecision): F[Unit] = decisions.offer(decision)

  /** Every request received, in order. */
  def requests: F[Vector[ApprovalRequest]] = received.get

object ScriptedApprover:
  def apply[F[_]: Concurrent](decisions: ApprovalDecision*): F[ScriptedApprover[F]] =
    for
      queue <- Queue.unbounded[F, ApprovalDecision]
      _ <- decisions.toList.traverse_(queue.offer)
      received <- Ref.of[F, Vector[ApprovalRequest]](Vector.empty)
    yield new ScriptedApprover(queue, received)
