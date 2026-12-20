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
import scala.concurrent.duration.*
import sig.model.*

class AgentSpecSuite extends munit.FunSuite:

  private def tool(name: String) = ToolSpec.readOnly(ToolName(name), "d", Json.obj())

  test("a spec with defaults is valid"):
    assert(AgentSpec.of().isRight)

  test("duplicate tool names are rejected, naming the duplicate"):
    val result = AgentSpec.of(tools = Vector(tool("a"), tool("b"), tool("a")))
    assertEquals(result.left.toOption, Some("duplicate tool names: a"))

  test("an empty tool name is rejected"):
    assert(AgentSpec.of(tools = Vector(tool(""))).isLeft)

  test("every invalid budget and retry field is reported at once"):
    val bad = Budget(0, -1, 0, Duration.Zero, Some(0), Some(0))
    val Left(msg) = AgentSpec.of(budget = bad, retry = RetryPolicy(0)): @unchecked
    List(
      "maxModelCalls",
      "maxToolCalls",
      "maxConcurrentTools",
      "deadline",
      "maxTotalTokens",
      "maxOutputTokensPerCall",
      "maxAttemptsPerCall"
    )
      .foreach(field => assert(msg.contains(field), s"missing $field in: $msg"))

  test("a side-effecting tool that does not halt on an unknown outcome is rejected (ADR-0015)"):
    val unsafe = ToolSpec
      .sideEffecting(ToolName("pay"), "d", Json.obj())
      .copy(onUnknown = UnknownOutcomePolicy.ReportToModel)
    assertEquals(
      AgentSpec.of(tools = Vector(unsafe)).left.toOption,
      Some("side-effecting tools must halt on an unknown outcome (ADR-0015): pay")
    )

  test("a read-only tool may be configured to halt on an unknown outcome"):
    val strict =
      ToolSpec.readOnly(ToolName("search"), "d", Json.obj()).copy(onUnknown = UnknownOutcomePolicy.Halt)
    assert(AgentSpec.of(tools = Vector(strict)).isRight)

  test("tools are found by name"):
    val spec = AgentSpec.of(tools = Vector(tool("a"), tool("b"))).toOption.get
    assertEquals(spec.tool(ToolName("b")).map(_.name), Some(ToolName("b")))
    assertEquals(spec.tool(ToolName("c")), None)
