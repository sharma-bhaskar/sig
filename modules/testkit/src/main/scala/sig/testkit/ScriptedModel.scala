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

import cats.effect.{Ref, Temporal}
import cats.syntax.all.*
import fs2.Stream
import io.circe.Json
import sig.machine.*
import sig.model.*
import sig.runtime.*

import scala.concurrent.duration.*

/**
 * One scripted model response: chunks to stream, then how the stream ends.
 *
 * @param chunkDelay
 *   time to wait before each chunk, so tests under `TestControl` can interleave chunks with deadlines,
 *   cancels and tool completions deterministically
 * @param expectation
 *   an optional check on the call this reply answers; a call that fails it makes the stream fail
 */
final case class Reply(
    chunks: Vector[ModelChunk],
    ending: Reply.Ending,
    chunkDelay: FiniteDuration,
    expectation: Option[(String, ModelCall => Boolean)]
):
  def withUsage(inputTokens: Long, outputTokens: Long): Reply =
    copy(ending = Reply.Ending.Complete(Some(Usage(inputTokens, outputTokens))))

  def withChunkDelay(delay: FiniteDuration): Reply = copy(chunkDelay = delay)

  /** Ends with a provider failure after the chunks, as a provider does when a stream breaks mid-response. */
  def thenFail(error: ModelError): Reply = copy(ending = Reply.Ending.Fail(error))

  /** Ends without completing: the provider closed the stream early. */
  def truncated: Reply = copy(ending = Reply.Ending.Truncate)

  def expecting(description: String)(check: ModelCall => Boolean): Reply =
    copy(expectation = Some(description -> check))

object Reply:
  enum Ending derives CanEqual:
    case Complete(usage: Option[Usage])
    case Fail(error: ModelError)
    case Raise(error: Throwable)
    case Truncate

  private def of(chunks: Vector[ModelChunk]): Reply =
    Reply(chunks, Ending.Complete(None), Duration.Zero, None)

  /** A final text answer, streamed word by word. The chunks concatenate to exactly `text`. */
  def text(text: String): Reply = of(words(text).map(ModelChunk.Text(_)))

  /** Optional text, then the given tool calls. */
  def toolCalls(text: String, calls: ToolCall*): Reply =
    of(words(text).map(ModelChunk.Text(_)) ++ calls.map(ModelChunk.ToolCallChunk(_)))

  /** A single tool call and no text. */
  def toolCall(id: String, tool: String, arguments: Json): Reply =
    toolCalls("", ToolCall(CallId(id), ToolName(tool), arguments))

  /** A failure before any chunk. */
  def failure(message: String, retryable: Boolean): Reply =
    Reply(Vector.empty, Ending.Fail(ModelError(message, retryable)), Duration.Zero, None)

  /** An unexpected exception (not a `ModelCallException`) before any chunk. */
  def crash(error: Throwable): Reply = Reply(Vector.empty, Ending.Raise(error), Duration.Zero, None)

  private def words(text: String): Vector[String] =
    if text.isEmpty then Vector.empty else text.split("(?<=\\s)").toVector

/** Raised when the model is called more times than its script has replies. */
final class ScriptExhausted(val call: Int, val replies: Int)
    extends RuntimeException(s"scripted model: call $call has no reply (the script has $replies)")

/** Raised when a call fails a reply's expectation. */
final class UnexpectedModelCall(val call: Int, val expectation: String)
    extends RuntimeException(s"scripted model: call $call did not match the expectation: $expectation")

/**
 * A deterministic, offline `ChatModel` that plays a script of replies in order, one per call.
 *
 * It records every call, fails calls beyond the script (so a run that loops more than expected fails visibly
 * instead of hanging), and counts open streams so tests can check that cancelled calls released their stream.
 */
final class ScriptedModel[F[_]] private (
    replies: Vector[Reply],
    next: Ref[F, Int],
    received: Ref[F, Vector[ModelCall]],
    open: Ref[F, Int]
)(using F: Temporal[F])
    extends ChatModel[F]:

  def stream(call: ModelCall): Stream[F, ModelStreamEvent] =
    Stream.eval(next.getAndUpdate(_ + 1) <* received.update(_ :+ call)).flatMap { index =>
      val number = index + 1
      replies.lift(index) match
        case None => Stream.raiseError[F](ScriptExhausted(number, replies.size))
        case Some(reply) =>
          reply.expectation match
            case Some((description, check)) if !check(call) =>
              Stream.raiseError[F](UnexpectedModelCall(number, description))
            case _ => Stream.bracket(open.update(_ + 1))(_ => open.update(_ - 1)) >> play(reply)
    }

  private def play(reply: Reply): Stream[F, ModelStreamEvent] =
    val chunks = Stream
      .emits(reply.chunks)
      .evalMap(chunk => F.sleep(reply.chunkDelay).whenA(reply.chunkDelay > Duration.Zero).as(chunk))
      .map(ModelStreamEvent.Chunk(_))
    val ending: Stream[F, ModelStreamEvent] = reply.ending match
      case Reply.Ending.Complete(usage) => Stream.emit(ModelStreamEvent.Completed(usage))
      case Reply.Ending.Fail(error) => Stream.raiseError[F](ModelCallException(error))
      case Reply.Ending.Raise(error) => Stream.raiseError[F](error)
      case Reply.Ending.Truncate => Stream.empty
    chunks ++ ending

  /** Every call received, in order, including calls beyond the script. */
  def calls: F[Vector[ModelCall]] = received.get

  /** Replies not yet used. */
  def remaining: F[Int] = next.get.map(used => (replies.size - used).max(0))

  /** Streams started and not yet finalized. Zero once every call has ended or been cancelled. */
  def openStreams: F[Int] = open.get

  /** Fails unless every reply was used and no call went beyond the script. */
  def assertExhausted: F[Unit] = next.get.flatMap { used =>
    F.raiseError(AssertionError(s"scripted model: ${replies.size - used} of ${replies.size} replies unused"))
      .whenA(used < replies.size) *>
      F.raiseError(
        AssertionError(s"scripted model: called $used times; the script has ${replies.size} replies")
      ).whenA(used > replies.size)
  }

object ScriptedModel:
  def apply[F[_]: Temporal](replies: Reply*): F[ScriptedModel[F]] =
    (Ref.of[F, Int](0), Ref.of[F, Vector[ModelCall]](Vector.empty), Ref.of[F, Int](0)).mapN(
      new ScriptedModel(replies.toVector, _, _, _)
    )
