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

// README quickstart: keep the two in step (CI runs this file).
import cats.effect.{IO, IOApp}
import io.circe.{Codec, Json}
import io.circe.syntax.*
import sig.model.*
import sig.runtime.*
import sig.testkit.{Reply, ScriptedModel}

object Quickstart extends IOApp.Simple:

  // 1. Typed tool input and output: Sig decodes the model's arguments into `City` before your code runs.
  final case class City(name: String) derives Codec.AsObject
  final case class Weather(city: String, celsius: Int) derives Codec.AsObject

  val weather: Tool[IO, City, Weather] =
    Tool.readOnly[IO, City, Weather](
      "get_weather",
      "Current temperature for a city",
      Json.obj(
        "type" -> "object".asJson,
        "properties" -> Json.obj("name" -> Json.obj("type" -> "string".asJson))
      )
    )(city => IO.pure(Weather(city.name, 21)))

  def run: IO[Unit] =
    SigRuntime.resource[IO]().use { runtime =>
      for
        // 2. A model. Offline here: a scripted model that asks for the tool, then answers.
        model <- ScriptedModel[IO](
          Reply.toolCalls("", ToolCall(CallId("call-1"), ToolName("get_weather"), City("Lisbon").asJson)),
          Reply.text("It is 21°C in Lisbon.")
        )
        // 3. The agent: validated up front; an invalid one is a typed `InvalidAgent` error.
        agent <- IO.fromEither(Agent.of[IO](model, Vector(weather), instructions = Some("Be brief.")))
        // 4. Run it: stream the events, then read the result.
        result <- runtime.start(agent, Vector(Message.User("What's the weather in Lisbon?"))).use { run =>
          run.events.evalMap(event => IO.println(event)).compile.drain *> run.result
        }
        _ <- IO.println(s"Outcome: ${result.outcome}")
      yield ()
    }
