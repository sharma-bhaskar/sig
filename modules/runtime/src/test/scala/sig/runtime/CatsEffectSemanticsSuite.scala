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

package sig.runtime

import cats.effect.{IO, Outcome as Exit, Ref}
import cats.effect.std.Supervisor
import cats.effect.testkit.TestControl
import munit.CatsEffectSuite

import scala.concurrent.duration.*

/**
 * The Cats Effect behaviour increment 8 relies on (M0_PLAN.md, increment 8), pinned by tests so that an
 * upgrade that changed it would fail here first, not in the interpreter.
 */
class CatsEffectSemanticsSuite extends CatsEffectSuite:

  private val stubborn: IO[String] = IO.uncancelable(_ => IO.sleep(10.seconds)).as("finished")

  test("fiber.cancel waits for an uncancelable region to finish"):
    val program = for
      f <- stubborn.start
      _ <- IO.sleep(1.second)
      t0 <- IO.monotonic
      _ <- f.cancel
      t1 <- IO.monotonic
    yield t1 - t0
    TestControl.executeEmbed(program).assertEquals(9.seconds)

  test("racing fiber.cancel against a timer does NOT stop waiting: cancel itself waits uninterruptibly"):
    val program = for
      f <- stubborn.start
      _ <- IO.sleep(1.second)
      _ <- IO.race(f.cancel, IO.sleep(2.seconds))
      t <- IO.monotonic
    yield t
    // Not 3s: the race cannot interrupt the losing `cancel`, so it lasts until the body ends.
    TestControl.executeEmbed(program).assertEquals(10.seconds)

  test("a background cancellation lets the caller stop waiting, and still takes effect later"):
    // The body is uncancelable for 10s, then cancelable: the request made at 1s cancels it at 10s.
    val body = IO.uncancelable(_ => IO.sleep(10.seconds)) *> IO.sleep(1.hour).as("ran on")
    val program = for
      f <- body.start
      _ <- IO.sleep(1.second)
      _ <- f.cancel.start
      raced <- IO.race(f.join, IO.sleep(2.seconds))
      t <- IO.monotonic
      exit <- f.join
      end <- IO.monotonic
    yield (raced.isRight, t, exit.isCanceled, end)
    TestControl.executeEmbed(program).assertEquals((true, 3.seconds, true, 10.seconds))

  test("a cancelled body that is uncancelable to the end completes normally"):
    val program = for
      f <- stubborn.start
      _ <- IO.sleep(1.second)
      _ <- f.cancel.start
      exit <- f.join
    yield exit match
      case Exit.Succeeded(_) => "succeeded"
      case Exit.Canceled() => "canceled"
      case Exit.Errored(_) => "errored"
    TestControl.executeEmbed(program).assertEquals("succeeded")

  test("a fiber supervised elsewhere outlives the fiber that started it"):
    val program = Supervisor[IO](await = false).use { sup =>
      for
        done <- Ref[IO].of(false)
        starter <- sup.supervise(IO.sleep(5.seconds) *> done.set(true)).start
        _ <- starter.join
        _ <- starter.cancel // the starter is gone; the supervised fiber is not its child
        _ <- IO.sleep(6.seconds)
        d <- done.get
      yield d
    }
    TestControl.executeEmbed(program).assertEquals(true)

  test("releasing a supervisor cancels its fibers and waits for uncancelable ones: shutdown is unbounded"):
    val program = for
      exits <- Ref[IO].of(List.empty[String])
      t0 <- IO.monotonic
      _ <- Supervisor[IO](await = false).use { sup =>
        sup.supervise(stubborn.guaranteeCase(e => exits.update(_ :+ s"stubborn:${e.isCanceled}"))) *>
          sup.supervise(IO.never[Unit].guaranteeCase(e => exits.update(_ :+ s"never:${e.isCanceled}"))) *>
          IO.sleep(1.second)
      }
      t1 <- IO.monotonic
      seen <- exits.get
    yield (t1 - t0, seen.sorted)
    // Release takes as long as the uncancelable body (10s), which then completes normally.
    TestControl.executeEmbed(program).assertEquals((10.seconds, List("never:true", "stubborn:false")))

  test("guaranteeCase finalizers run on the body's own termination, whoever is waiting"):
    val program = for
      exit <- Ref[IO].of(Option.empty[String])
      f <- stubborn.guaranteeCase {
        case Exit.Succeeded(_) => exit.set(Some("succeeded"))
        case Exit.Canceled() => exit.set(Some("canceled"))
        case Exit.Errored(_) => exit.set(Some("errored"))
      }.start
      _ <- IO.sleep(1.second)
      _ <- f.cancel.start
      _ <- IO.race(f.join, IO.sleep(1.second)) // stop waiting at 2s
      early <- exit.get
      _ <- IO.sleep(9.seconds)
      late <- exit.get
    yield (early, late)
    // A fully uncancelable body completes normally; the request does not turn its success into a cancel.
    TestControl.executeEmbed(program).assertEquals((None, Some("succeeded")))

  test(
    "a fiber cancelled before it starts runs nothing, not even onCancel: keepers cannot finalize themselves"
  ):
    val program = for
      ran <- Ref[IO].of(false)
      f <- IO.uncancelable(poll => poll(IO.never[Unit]).onCancel(ran.set(true))).start
      _ <- f.cancel
      r <- ran.get
    yield r
    TestControl.executeEmbed(program).assertEquals(false)

  test("the same holds for a fiber its supervisor's release cancels before it starts"):
    val program = for
      ran <- Ref[IO].of(false)
      _ <- Supervisor[IO](await = false).use(sup =>
        sup.supervise(IO.uncancelable(poll => poll(IO.never[Unit]).onCancel(ran.set(true))))
      )
      r <- ran.get
    yield r
    TestControl.executeEmbed(program).assertEquals(false)

  // Real time, small sleeps: blocking code cannot run under TestControl.

  test("IO.blocking is not interrupted: cancel waits for the blocking call to return"):
    for
      f <- IO.blocking(Thread.sleep(400)).start
      _ <- IO.sleep(50.millis)
      t0 <- IO.monotonic
      _ <- f.cancel
      t1 <- IO.monotonic
    yield assert(t1 - t0 >= 250.millis, s"cancel returned after ${(t1 - t0).toMillis} ms")

  test("IO.interruptible is interrupted: cancel returns promptly"):
    for
      f <- IO.interruptible(Thread.sleep(10000)).start
      _ <- IO.sleep(50.millis)
      t0 <- IO.monotonic
      _ <- f.cancel
      t1 <- IO.monotonic
    yield assert(t1 - t0 < 2.seconds, s"cancel returned after ${(t1 - t0).toMillis} ms")
