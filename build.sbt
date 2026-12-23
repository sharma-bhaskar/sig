import org.typelevel.sbt.gha.{Permissions, PermissionValue}

// SIG: Scala Intelligence Gateway. The group id is a placeholder until a domain is chosen (see ROADMAP.md).
ThisBuild / tlBaseVersion := "0.0"
ThisBuild / organization := "io.github.sigruntime"
ThisBuild / organizationName := "Sig contributors"
ThisBuild / startYear := Some(2026)
ThisBuild / licenses := Seq(License.Apache2)
ThisBuild / developers := List.empty

val Scala3 = "3.3.7"
ThisBuild / scalaVersion := Scala3
ThisBuild / crossScalaVersions := Seq(Scala3)

// `==` only between types that declare they may be compared (CanEqual), in main and test code alike.
ThisBuild / scalacOptions += "-language:strictEquality"

ThisBuild / githubWorkflowJavaVersions := Seq(JavaSpec.temurin("17"))
// Nothing is published during M0.
ThisBuild / tlCiReleaseBranches := Seq.empty

// Run the examples in CI too: they are the README's quickstart and must keep working.
ThisBuild / githubWorkflowBuildPostamble += WorkflowStep.Sbt(
  List(
    "examples/run",
    "examples/runMain sig.examples.PureMachineDemo",
    "examples/runMain sig.examples.Quickstart",
    "examples/runMain sig.examples.TypedTools",
    "examples/runMain sig.examples.CustomModel",
    "examples/runMain sig.examples.BudgetsAndCancellation",
    "examples/runMain sig.examples.TestingAndReplay",
    "examples/runMain sig.examples.SupportAgentDemo"
  ),
  name = Some("Run the examples"),
  cond = Some("matrix.java == 'temurin@17' && matrix.os == 'ubuntu-22.04'")
)

// The dependency-graph job needs to write a snapshot. Grant that to this job only, rather than making the
// repository's default workflow token read-write for every job.
ThisBuild / githubWorkflowAddedJobs ~= (_.map { job =>
  if (job.id == "dependency-submission")
    job.withPermissions(Some(Permissions.Specify.defaultRestrictive.withContents(PermissionValue.Write)))
  else job
})

val circeVersion = "0.14.15"
val catsEffectVersion = "3.7.1"
val fs2Version = "3.16.0"
val munitCatsEffectVersion = "2.2.1"
val munitVersion = "1.3.7"
val munitScalaCheckVersion = "1.3.1"
val scalaCheckVersion = "1.19.0"

lazy val root = tlCrossRootProject.aggregate(core, runtime, testkit, examples)

lazy val core = project
  .in(file("modules/core"))
  .settings(
    name := "sig-core",
    libraryDependencies ++= Seq(
      "io.circe" %% "circe-core" % circeVersion,
      "io.circe" %% "circe-parser" % circeVersion % Test,
      "org.scalameta" %% "munit" % munitVersion % Test,
      "org.scalameta" %% "munit-scalacheck" % munitScalaCheckVersion % Test,
      "org.scalacheck" %% "scalacheck" % scalaCheckVersion % Test
    )
  )

// The effectful layer: the provider and tool SPI, and the interpreter that drives the pure machine.
lazy val runtime = project
  .in(file("modules/runtime"))
  .dependsOn(core)
  .settings(
    name := "sig-runtime",
    libraryDependencies ++= Seq(
      "org.typelevel" %% "cats-effect" % catsEffectVersion,
      "co.fs2" %% "fs2-core" % fs2Version,
      "io.circe" %% "circe-parser" % circeVersion % Test,
      "org.scalameta" %% "munit" % munitVersion % Test,
      "org.typelevel" %% "munit-cats-effect" % munitCatsEffectVersion % Test,
      "org.typelevel" %% "cats-effect-testkit" % catsEffectVersion % Test
    )
  )

// Offline test support for users of Sig (scripted model, scripted approver). Its own tests are also the
// end-to-end tests of the runtime, which avoids a runtime <-> testkit test-dependency cycle.
lazy val testkit = project
  .in(file("modules/testkit"))
  .dependsOn(runtime)
  .settings(
    name := "sig-testkit",
    libraryDependencies ++= Seq(
      "io.circe" %% "circe-parser" % circeVersion % Test,
      "org.scalameta" %% "munit" % munitVersion % Test,
      "org.typelevel" %% "munit-cats-effect" % munitCatsEffectVersion % Test,
      "org.typelevel" %% "cats-effect-testkit" % catsEffectVersion % Test
    )
  )

lazy val examples = project
  .in(file("modules/examples"))
  .enablePlugins(NoPublishPlugin)
  .dependsOn(core, runtime, testkit)
  .settings(
    name := "sig-examples",
    Compile / run / mainClass := Some("sig.examples.LiveRunDemo"),
    run / fork := true,
    // Unpublished: no API docs (and IOApp's inherited docs carry links scaladoc cannot resolve).
    Compile / doc / sources := Seq.empty,
    libraryDependencies ++= Seq(
      "io.circe" %% "circe-parser" % circeVersion,
      "org.scalameta" %% "munit" % munitVersion % Test
    )
  )
