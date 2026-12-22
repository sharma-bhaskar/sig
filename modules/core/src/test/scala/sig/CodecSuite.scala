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

import io.circe.{Decoder, Encoder}
import io.circe.parser.parse
import io.circe.syntax.*
import munit.ScalaCheckSuite
import org.scalacheck.Prop.forAll
import org.scalacheck.Test.Parameters
import sig.machine.*
import sig.model.*
import Generators.given

/** The journal (observations) and the event stream must survive JSON round trips unchanged. */
class CodecSuite extends ScalaCheckSuite:

  override def scalaCheckTestParameters: Parameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(1000)

  private def roundTrips[A: Encoder: Decoder](a: A)(using CanEqual[A, A]): Boolean =
    parse(a.asJson.noSpaces).flatMap(_.as[A]).exists(_ == a)

  property("every observation round-trips through JSON text"):
    forAll((o: Observation) => roundTrips(o))

  property("every run event round-trips through JSON text"):
    forAll((e: RunEvent) => roundTrips(e))

  property("every message round-trips through JSON text"):
    forAll((m: Message) => roundTrips(m))

  test("observation JSON uses a readable type discriminator (journal format is pinned)"):
    val obs: Observation = Observation.ToolFinished(CommandId(7), ToolOutcome.Unknown(UnknownReason.TimedOut))
    assertEquals(
      obs.asJson.noSpaces,
      """{"command":7,"outcome":{"reason":{"type":"TimedOut"},"type":"Unknown"},"type":"ToolFinished"}"""
    )

  test("a singleton observation encodes as just its type"):
    assertEquals((Observation.DeadlineReached: Observation).asJson.noSpaces, """{"type":"DeadlineReached"}""")

  test("an unknown observation type is rejected, not silently mapped"):
    assert(parse("""{"type":"SomethingElse"}""").flatMap(_.as[Observation]).isLeft)
