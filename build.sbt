import org.typelevel.sbt.gha.{Permissions, PermissionValue}

// Working name: the organization and package will change when the project is renamed (see ROADMAP.md).
ThisBuild / tlBaseVersion := "0.0"
ThisBuild / organization := "io.github.sigruntime"
ThisBuild / organizationName := "Sig contributors"
ThisBuild / startYear := Some(2026)
ThisBuild / licenses := Seq(License.Apache2)
ThisBuild / developers := List.empty

val Scala3 = "3.3.7"
ThisBuild / scalaVersion := Scala3
ThisBuild / crossScalaVersions := Seq(Scala3)

ThisBuild / githubWorkflowJavaVersions := Seq(JavaSpec.temurin("17"))
// Nothing is published during M0.
ThisBuild / tlCiReleaseBranches := Seq.empty

// The dependency-graph job needs to write a snapshot. Grant that to this job only, rather than making the
// repository's default workflow token read-write for every job.
ThisBuild / githubWorkflowAddedJobs ~= (_.map { job =>
  if (job.id == "dependency-submission")
    job.withPermissions(Some(Permissions.Specify.defaultRestrictive.withContents(PermissionValue.Write)))
  else job
})

val circeVersion = "0.14.15"
val munitVersion = "1.3.7"
val munitScalaCheckVersion = "1.3.1"
val scalaCheckVersion = "1.19.0"

lazy val root = tlCrossRootProject.aggregate(core, examples)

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

lazy val examples = project
  .in(file("modules/examples"))
  .enablePlugins(NoPublishPlugin)
  .dependsOn(core)
  .settings(
    name := "sig-examples",
    libraryDependencies += "io.circe" %% "circe-parser" % circeVersion
  )
