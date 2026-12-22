# Sig (working name)

A Typelevel-native runtime for executing LLM agents in Scala 3 and Cats Effect: inspectable, bounded,
cancellable and replayable.

- **Typed tools.** A tool takes and returns your own case classes. Sig decodes and validates the model's
  arguments before your code runs.
- **Safe by default.** Side-effecting tools need approval, a call runs only if its exact arguments were
  approved, and an unknown outcome is never retried.
- **Bounded.** Budgets cap model calls, tool calls, tokens, concurrency and wall time.
- **Honest cancellation.** Sig says what it can and cannot stop, and records anything still running after a
  run ends.
- **Replayable.** Every run is a pure state machine fed by a journal of observations. Replaying the journal
  reproduces the run exactly.

> **Status: pre-release, not yet on Maven Central.** M0 increments 0–8 are done: the state machine, typed
> tools, approvals, budgets, parallel tools, timeouts and cancellation. The only model so far is a scripted
> one for offline use and tests; real providers (OpenAI, Anthropic) come in M1. The API will change, and
> "Sig" is a working name.

## Use it

Requires JDK 17 or later and [sbt](https://www.scala-sbt.org/).

**1. Publish Sig to your local Ivy repository** (until it is on Maven Central):

```sh
git clone https://github.com/sharma-bhaskar/sig.git
cd sig
sbt 'set ThisBuild / version := "0.0.0-LOCAL"' publishLocal
```

You can ignore the warnings about `gpg`: local artifacts are not signed.

**2. Add it to your project** (Scala 3.3 or later):

```scala
libraryDependencies ++= Seq(
  "io.github.sigruntime" %% "sig-runtime" % "0.0.0-LOCAL",
  "io.github.sigruntime" %% "sig-testkit" % "0.0.0-LOCAL" // the scripted model; use % Test once real providers exist
)
```

**3. Run an agent.** This is
[`Quickstart.scala`](modules/examples/src/main/scala/sig/examples/Quickstart.scala). CI runs it, so it stays
correct:

```scala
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
```

Output (abridged):

```text
RunStarted(1)
ToolExecutionStarted(2,ToolCall(call-1,get_weather,{"name":"Lisbon"}))
ToolFinished(2,...,Succeeded({"city":"Lisbon","celsius":21}))
TextDelta(3,It ) ...
RunFinished(Succeeded(It is 21°C in Lisbon.))
Outcome: Succeeded(It is 21°C in Lisbon.)
```

## The main pieces

| You want to | Use |
|---|---|
| Define a tool that only reads | `Tool.readOnly[F, In, Out](name, description, jsonSchema)(in => F[Out])`. It runs automatically. |
| Define a tool that changes something | `Tool.sideEffecting[F, In, Out](...)`. It requires approval by default; `.withPolicy(ToolPolicy.Auto)` for trusted tools. |
| Reject bad arguments before the tool runs | `.validated(in => Either.cond(ok, (), "why"))` |
| Approve or deny calls | `Approver[F](request => F[ApprovalDecision])`, passed to `Agent.of`. The default denies everything. |
| Limit a tool's running time | `.withTimeout(5.seconds)`. Sig asks it to stop; see the cancellation notes below. |
| Cap the run | `Agent.of(..., budget = Budget.default.copy(maxModelCalls = 4, deadline = 30.seconds))` |
| Watch a run live | `runtime.start(agent, input).use(run => run.events...)`, or `runtime.run(agent, input)` as an FS2 stream |
| Just get the answer | `runtime.runToEnd(agent, input)`, giving a `RunResult` with `outcome`, `events`, `state` and `journal` |
| Stop a run | `run.cancel`, or release the `start` resource |
| Know that nothing is still running | `run.settled`, which completes once every tool the run started has terminated |
| Test without a model | `ScriptedModel[IO](Reply.text(...), Reply.toolCalls(...))` and `ScriptedApprover` from `sig-testkit` |
| Replay a run offline | `Machine.run(agent.spec, result.observations) == result.trace` |

Errors you can match on: an invalid agent is `InvalidAgent(problems)`, an invalid runtime configuration is
`InvalidRuntimeConfig`, and outcomes are `Outcome.Succeeded | Stopped(reason) | Cancelled(source) |
Failed(error)`.

**Cancellation, honestly.** Sig asks running tools to stop and waits up to `RuntimeConfig.cancelGrace`
(default 5 s). It cannot forcibly stop blocking or uncancelable code, and runtime shutdown waits for every
tool to finish, however long that takes. A tool that keeps running is reported as `Unknown(Abandoned)` to
the model, and its eventual outcome is recorded. See [ARCHITECTURE.md section 6](ARCHITECTURE.md).

## Examples

```sh
sbt "examples/runMain sig.examples.Quickstart"      # the code above
sbt examples/run                                    # a support agent: lookup, approval rule, refund
sbt "examples/runMain sig.examples.PureMachineDemo" # the pure state machine, step by step
```

## Design documents

1. [ARCHITECTURE.md](ARCHITECTURE.md): the execution model and its guarantees
2. [docs/adr/](docs/adr/README.md): architecture decision records
3. [M0_PLAN.md](M0_PLAN.md): the first milestone and its progress
4. [ROADMAP.md](ROADMAP.md): V0 to V2, as a hypothesis

## Development

```sh
sbt test        # compile and run all tests
sbt prePR       # add license headers, format sources, regenerate the CI workflow
```

Compiled with `-language:strictEquality`: `==` only compiles between types that declare they can be compared.

CI ([`.github/workflows/ci.yml`](.github/workflows/ci.yml), generated by sbt-typelevel) runs on every push
and pull request. It checks headers, formatting and the workflow, runs the tests, binary compatibility and
scaladoc with warnings as errors, then runs the examples.

## License

Apache 2.0. See [LICENSE](LICENSE).
