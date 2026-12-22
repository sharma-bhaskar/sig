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

import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*

/**
 * Every Scala code block in README.md must be, verbatim, a snippet marked in an example (`// snippet:name`
 * ... `// end:name`), and every marked snippet must be in the README. The examples compile and CI runs them,
 * so the README's code is known to work.
 */
class ReadmeSnippetsSuite extends munit.FunSuite:

  private val root: Path =
    Iterator
      .iterate(Paths.get(sys.props("user.dir")).toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(dir => Files.exists(dir.resolve("README.md")) && Files.exists(dir.resolve("build.sbt")))
      .getOrElse(sys.error("README.md not found"))

  private def dedent(lines: List[String]): String =
    val indent = lines.filter(_.trim.nonEmpty).map(_.takeWhile(_ == ' ').length).minOption.getOrElse(0)
    lines.map(_.drop(indent).replaceAll("\\s+$", "")).mkString("\n").trim

  private val snippets: Map[String, String] =
    val sources = Files
      .walk(root.resolve("modules/examples/src/main/scala"))
      .iterator
      .asScala
      .filter(_.toString.endsWith(".scala"))
    sources.flatMap { file =>
      val lines = Files.readAllLines(file).asScala.toList
      lines.zipWithIndex.collect {
        case (line, start) if line.trim.startsWith("// snippet:") =>
          val name = line.trim.stripPrefix("// snippet:")
          val end = lines.indexWhere(_.trim == s"// end:$name", start)
          assert(end > start, s"$file: snippet $name has no end marker")
          name -> dedent(lines.slice(start + 1, end))
      }
    }.toMap

  private val readmeBlocks: List[String] =
    val lines = Files.readAllLines(root.resolve("README.md")).asScala.toList
    lines.zipWithIndex.collect {
      case (line, start) if line.trim == "```scala" =>
        dedent(lines.drop(start + 1).takeWhile(_.trim != "```"))
    }

  test("every Scala block in the README is a compiled example snippet"):
    val known = snippets.values.toSet
    readmeBlocks.foreach { block =>
      assert(known.contains(block), s"README block is not an example snippet:\n$block")
    }

  test("every example snippet appears in the README"):
    val shown = readmeBlocks.toSet
    snippets.foreach { (name, code) => assert(shown.contains(code), s"snippet '$name' is not in the README") }
