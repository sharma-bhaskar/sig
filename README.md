# SIG: Scala Intelligence Gateway

**Bring your own model. Build intelligent agents. Execute with confidence.**

SIG is an open-source, model-agnostic AI agent framework and execution runtime for Scala 3, built on
[Cats Effect](https://typelevel.org/cats-effect/) and [FS2](https://fs2.io/).

[![CI](https://github.com/sharma-bhaskar/sig/actions/workflows/ci.yml/badge.svg)](https://github.com/sharma-bhaskar/sig/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](LICENSE)

> **Status: early development, pre-release.** SIG is not published to Maven Central and is not ready for
> production. **No real LLM provider is implemented yet**: today you run agents with your own `ChatModel`
> implementation, or with the scripted model for tests. Interfaces will change. See [what works today](#model-support).

## Why SIG

An agent is a loop: ask a model, run the tools it asks for, feed the results back, repeat. Writing that loop
is easy. Running it safely is not: tools have side effects, models fail and retry, runs must be cancelled
and bounded, and when something goes wrong you need to know exactly what happened.

SIG makes the loop itself a first-class, typed, testable thing:

- **Your model, not ours.** Models plug in through one small streaming interface, `ChatModel`. Nothing in
  the agent loop depends on a provider.
- **Typed end to end.** Tools take and return your own case classes. Arguments are decoded and validated
  before your code runs. Errors are values you can match on, and the build uses strict equality.
- **Controlled execution.** Side-effecting tools need approval of the exact call, and their effects are
  never retried when the outcome is unknown. Budgets cap model calls, tool calls, tokens, concurrency and
  wall time.
- **Honest cancellation.** Cancelling a run stops what can be stopped, finalizes resources, and records
  anything that could not be stopped instead of pretending it did.
- **Deterministic replay.** The agent loop is a pure state machine. A run's journal of observations replays
  it exactly, offline, without calling a model or a tool.
- **Functional composition.** Runs are Cats Effect `Resource`s and FS2 streams, so they compose with the
  rest of the Typelevel ecosystem.

## How it works

```text
            your application
                  │  Agent.of(model, tools, approver, budget)     runtime.start / run / runToEnd
                  ▼
 ┌──────────────────────────────────────────────────────────────────────────────────────────────┐
 │ SIG runtime (Cats Effect)                                                                    │
 │                                                                                              │
 │   ┌──────────────────────┐ commands  ┌──────────────────────────────────────────────────┐    │
 │   │ Pure state machine   │──────────►│ Interpreter: owns every fiber and resource       │    │
 │   │ policies · budgets · │◄──────────│ approvals · bounded parallel tools · timeouts ·  │    │
 │   │ approvals · outcome  │ observ-   │ cancellation · event stream                      │    │
 │   └──────────────────────┘ ations    └──────┬───────────────────────────────┬───────────┘    │
 │          │ journal (replayable)             │ ChatModel SPI                 │ typed tools    │
 └──────────┼──────────────────────────────────┼───────────────────────────────┼────────────────┘
            ▼                                  ▼                               ▼
   offline replay and tests      ┌─────────────────────────────┐     your functions, APIs,
                                 │ available now:              │     databases
                                 │   your own ChatModel        │
                                 │   scripted model (testkit)  │
                                 │ planned, not implemented:   │
                                 │   OpenAI · Anthropic ·      │
                                 │   Gemini · DeepSeek ·       │
                                 │   Mistral · Ollama ·        │
                                 │   OpenAI-compatible         │
                                 └─────────────────────────────┘
```

The state machine decides; the interpreter acts. Because every decision is a pure function of the
observations so far, replay is exact and the rules (budgets, approvals, concurrency) are property-tested.

## Installation

SIG is not on Maven Central yet. Publish it to your local Ivy repository (requires JDK 17 or later and
[sbt](https://www.scala-sbt.org/)):

```sh
git clone https://github.com/sharma-bhaskar/sig.git
cd sig
sbt 'set ThisBuild / version := "0.0.0-LOCAL"' publishLocal
```

You can ignore the warnings about `gpg`: local artifacts are not signed. Then, in your project (Scala 3.3 or
later):

```sbt
libraryDependencies ++= Seq(
  "io.github.sigruntime" %% "sig-runtime" % "0.0.0-LOCAL",
  "io.github.sigruntime" %% "sig-testkit" % "0.0.0-LOCAL" // scripted model and approver, for tests and offline runs
)
```

| Module | Contents |
|---|---|
| `sig-core` | The pure state machine and data model. Depends only on Circe. |
| `sig-runtime` | The `ChatModel` SPI, typed tools, `Agent` and the Cats Effect runtime. |
| `sig-testkit` | `ScriptedModel` and `ScriptedApprover` for offline tests. |

## Quickstart

A complete program: a typed tool, a model, an agent, and a run whose events are streamed as they happen.
The model is scripted so this runs offline; swap in any `ChatModel`
([`Quickstart.scala`](modules/examples/src/main/scala/sig/examples/Quickstart.scala)).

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

```sh
sbt "examples/runMain sig.examples.Quickstart"
# ... ToolExecutionStarted, ToolFinished, TextDelta events ...
# Outcome: Succeeded(It is 21°C in Lisbon.)
```

## Typed tools

A tool is a function from your input type to your output type. SIG decodes the model's JSON arguments into
the input type, runs your validation, applies the tool's policy, and encodes the result
([`TypedTools.scala`](modules/examples/src/main/scala/sig/examples/TypedTools.scala)).

```scala
final case class OrderId(orderId: String) derives Codec.AsObject
final case class Order(orderId: String, status: String, cents: Int) derives Codec.AsObject
final case class Refund(orderId: String, cents: Int) derives Codec.AsObject
final case class Receipt(refundId: String) derives Codec.AsObject

// Read-only: runs as soon as the model asks. A raised ToolError is reported to the model as a failure.
val lookupOrder: Tool[IO, OrderId, Order] =
  Tool.readOnly[IO, OrderId, Order]("lookup_order", "Look up an order by id", Schemas.orderId)(o =>
    if o.orderId == "A-17" then IO.pure(Order("A-17", "delivered damaged", 1999))
    else IO.raiseError(ToolError(s"no order ${o.orderId}"))
  )

// Side-effecting: requires approval by default, and is never retried when its outcome is unknown.
def refund(made: Ref[IO, Vector[Refund]]): Tool[IO, Refund, Receipt] =
  Tool
    .sideEffecting[IO, Refund, Receipt]("refund", "Refund part or all of an order", Schemas.refund)(r =>
      made.update(_ :+ r).as(Receipt(s"R-${r.orderId}"))
    )
    .validated(r => Either.cond(r.cents > 0, (), "cents must be positive")) // checked before the body runs
    .withTimeout(10.seconds)

// Approves refunds up to $50. It sees the exact call, and only that call may run.
val approver: Approver[IO] = Approver(request =>
  IO.pure(
    request.call.arguments.as[Refund] match
      case Right(r) if r.cents <= 5000 => ApprovalDecision.Approved
      case _ => ApprovalDecision.Denied("refunds over $50 need a person")
  )
)
```

| Builder | Effect |
|---|---|
| `Tool.readOnly` | Runs automatically. An unknown outcome is reported to the model. |
| `Tool.sideEffecting` | Requires approval by default. An unknown outcome stops the run; it is never retried. |
| `.validated(in => Either[String, Unit])` | Rejects bad arguments before the body runs. |
| `.withPolicy(ToolPolicy.Auto / RequireApproval / Deny)` | Overrides the default policy. |
| `.withTimeout(duration)` | Asks the tool to stop after `duration` (see cancellation below). |
| `.withCancellation(CancellationMode.Uninterruptible)` | Never cancelled; always waited for. |

JSON Schemas for tools are written by hand for now; schema derivation is an open decision (ADR-0011).

## Bring your own model

Any model is a `ChatModel`: one method that streams a response for a request. The request holds the
instructions, the conversation and the tool specs; the response is text chunks, complete tool calls, and a
final `Completed` with token usage if the provider reports it. Retries, budgets, approvals and cancellation
are handled by SIG, not by the adapter.

This adapter turns any non-streaming completion endpoint into a `ChatModel`, then uses it for a toy
rule-based model
([`CustomModel.scala`](modules/examples/src/main/scala/sig/examples/CustomModel.scala)):

```scala
/** What a non-streaming endpoint returns: text, complete tool calls and, if reported, token usage. */
final case class Completion(text: String, toolCalls: Vector[ToolCall], usage: Option[Usage])

/**
 * Adapts any non-streaming endpoint to Sig's streaming SPI. The contract: emit chunks, then exactly one
 * `Completed`; acquire per-call resources inside the stream; report known failures as `ModelCallException`;
 * never retry inside the stream (retries are the run's decision and count against its budget).
 */
def fromCompletions(complete: ModelCall => IO[Completion]): ChatModel[IO] =
  new ChatModel[IO]:
    def stream(call: ModelCall): Stream[IO, ModelStreamEvent] =
      Stream.eval(complete(call)).flatMap { c =>
        Stream
          .emits(
            Option.when(c.text.nonEmpty)(ModelChunk.Text(c.text)).toVector ++
              c.toolCalls.map(ModelChunk.ToolCallChunk(_))
          )
          .map(ModelStreamEvent.Chunk(_)) ++ Stream.emit(ModelStreamEvent.Completed(c.usage))
      }

/** A toy "provider": asks for the clock tool once, then answers with its result. */
val ruleBased: ChatModel[IO] = fromCompletions { call =>
  val toolResult = call.request.messages.collectFirst {
    case Message.ToolResult(_, _, ToolResultContent.Output(value)) => value.noSpaces
  }
  toolResult match
    case None =>
      IO.pure(Completion("", Vector(ToolCall(CallId("t1"), ToolName("clock"), Json.obj())), None))
    case Some(time) =>
      IO.pure(
        Completion(s"The time is $time.", Vector.empty, Some(Usage(inputTokens = 42, outputTokens = 7)))
      )
}
```

[docs/MODEL_INTEGRATION.md](docs/MODEL_INTEGRATION.md) has the full contract, a guide to writing a provider
adapter, and a review of what OpenAI, Anthropic, Gemini, DeepSeek, Mistral, Ollama and OpenAI-compatible
endpoints need, including what the current interface cannot express yet (for example images, and the
reasoning state some models require to be passed back).

## Policies, budgets and cancellation

**Approval.** A side-effecting tool runs only after an `Approver` approves that exact call; approving
different arguments authorizes nothing. Without an approver, everything that needs approval is denied.
A failing approver is recorded apart from a denial, and also authorizes nothing.

**Budgets** are enforced by the state machine, so they hold however the model behaves
([`BudgetsAndCancellation.scala`](modules/examples/src/main/scala/sig/examples/BudgetsAndCancellation.scala)):

```scala
agent <- IO.fromEither(
  Agent.of[IO](
    model,
    Vector(slowSearch),
    budget = Budget.default.copy(
      maxModelCalls = 4, // model calls, retries included
      maxToolCalls = 8, // tool executions
      maxConcurrentTools = 2, // parallel tool bodies in this run
      deadline = 30.seconds, // wall time for the whole run
      maxTotalTokens = Some(20000L) // observed usage, or Sig's estimate when the provider reports none
    )
  )
)
```

When a budget runs out the run ends with `Outcome.Stopped(BudgetExhausted(limit))`. Every outcome is one of
`Succeeded(text)`, `Stopped(reason)`, `Cancelled(source)` or `Failed(error)`.

**Cancellation.** A run is a `Resource`; releasing it or calling `cancel` stops it:

```scala
runtime.start(agent, Vector(Message.User("Search for it."))).use { run =>
  for
    _ <- (IO.sleep(500.millis) *> run.cancel).start // e.g. the user pressed stop
    result <- run.result // completes within cancelGrace for a cooperative tool
    _ <- run.settled // completes once every tool the run started has terminated
  yield result.outcome
}
```

What SIG guarantees, and what it does not:

- After a cancel or deadline, no new model call or tool starts, and SIG-owned resources are finalized.
- A cooperative tool is asked to stop; `result` completes within `cancelGrace` (default 5 s).
- SIG **cannot** forcibly stop blocking or uncancelable code. Such a tool is reported to the model as
  `Unknown(Abandoned)`, keeps its concurrency slot until it really ends, and its late outcome is recorded.
- A side effect with an unknown outcome is never retried automatically.
- Runtime shutdown waits for every running tool to end, so it is **not** bounded in time.

Details: [ARCHITECTURE.md, section 6](ARCHITECTURE.md#6-cancellation-finalization-and-abandonment-what-is-and-is-not-guaranteed).

## Offline testing and deterministic replay

`sig-testkit` replaces the model and the approver with scripts, so agent behaviour can be tested without a
network, an API key or flakiness. Every run also records a journal of observations that reproduces it
exactly
([`TestingAndReplay.scala`](modules/examples/src/main/scala/sig/examples/TestingAndReplay.scala)):

```scala
for
  // A scripted model: each reply answers one model call, and can check what it was asked.
  model <- ScriptedModel[IO](
    Reply.toolCall("c1", "refund", Json.obj("orderId" -> "A-17".asJson)),
    Reply
      .text("Refunded.")
      .expecting("the refund result")(_.request.messages.exists {
        case Message.ToolResult(_, _, ToolResultContent.Output(_)) => true
        case _ => false
      })
  )
  approver <- ScriptedApprover[IO](ApprovalDecision.Approved) // answers approval requests in order
  agent <- IO.fromEither(Agent.of[IO](model, Vector(refund), Some(approver)))
  result <- runtime.runToEnd(agent, Vector(Message.User("Refund A-17.")))
  _ <- model.assertExhausted // every scripted reply was used
  asked <- approver.requests // exactly what the approver was shown
yield
  assert(result.outcome == Outcome.Succeeded("Refunded."))
  assert(asked.map(_.call.name) == Vector(ToolName("refund")))

  // Replay: the journal reproduces the run exactly, with no model, tool, approver or clock, and checks
  // that the agent still issues the same commands at every step.
  assert(Replay.run(agent.spec, result.journal).exists(_ == result.trace))
  // The journal is plain JSON, so it can be stored and replayed later.
  val stored = result.journal.asJson.noSpaces
  assert(decode[Journal](stored).flatMap(Replay.run(agent.spec, _)).exists(_ == result.trace))
```

Replay checks behaviour, not just the outcome: at every step the agent must issue the same commands it issued
when the run was recorded. If the agent changed since then (a tool removed, a policy changed), `Replay.run`
returns `ReplayError.Divergence`, naming the first step where it now behaves differently. The journal has a
format version, and contains prompts and tool outputs, so treat stored journals as sensitive data.

SIG's own timing behaviour (timeouts, grace periods, deadlines) is tested with Cats Effect's `TestControl`
on virtual time, and the state machine with property-based tests.

## Model support

| Integration | Status |
|---|---|
| Your own `ChatModel` implementation | **Available** |
| Scripted model (`sig-testkit`), for tests and offline runs | **Available** |
| OpenAI | Planned: one of OpenAI or Anthropic is the first adapter (milestone M1) |
| Anthropic | Planned: one of OpenAI or Anthropic is the first adapter (milestone M1) |
| Google Gemini | Planned, not started |
| DeepSeek | Planned, not started |
| Mistral | Planned, not started |
| Ollama and locally hosted models | Planned, not started |
| OpenAI-compatible endpoints | Planned, not started |

The interface supports text and tool calling. Images, structured output and provider-specific features
(prompt caching, reasoning settings) are not supported yet; see
[docs/MODEL_INTEGRATION.md](docs/MODEL_INTEGRATION.md).

## Examples

All examples run offline, and CI runs every one of them.

```sh
sbt "examples/runMain sig.examples.Quickstart"             # the quickstart above
sbt "examples/runMain sig.examples.TypedTools"             # typed tools, validation, an approval rule
sbt "examples/runMain sig.examples.CustomModel"            # a custom ChatModel
sbt "examples/runMain sig.examples.BudgetsAndCancellation" # budgets and cancelling a run
sbt "examples/runMain sig.examples.TestingAndReplay"       # scripted tests and replay
sbt "examples/runMain sig.examples.SupportAgentDemo"       # the M0 demo: approvals, a denial, a cancel, replay
sbt examples/run                                           # a support agent, with its event stream
sbt "examples/runMain sig.examples.PureMachineDemo"        # the state machine, one observation at a time
```

## Documentation and roadmap

- [ARCHITECTURE.md](ARCHITECTURE.md): the execution model and its guarantees.
- [docs/adr/](docs/adr/README.md): architecture decision records.
- [docs/MODEL_INTEGRATION.md](docs/MODEL_INTEGRATION.md): the model SPI and provider review.
- [ROADMAP.md](ROADMAP.md): from this milestone to providers, persistence and durability (a plan, not a promise).
- [M0_PLAN.md](M0_PLAN.md): the current milestone and its progress.

## Contributing

Issues describing your use case, provider or missing piece are the most valuable contribution right now. For
code, read [CONTRIBUTING.md](CONTRIBUTING.md): it covers building, tests, and the rule that README code must
compile.

## License

Apache License 2.0. See [LICENSE](LICENSE).
