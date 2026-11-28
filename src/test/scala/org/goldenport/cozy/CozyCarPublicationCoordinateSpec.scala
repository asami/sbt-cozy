package org.goldenport.cozy

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import io.circe.Json
import io.circe.parser.parse
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import sbt._

/*
 * @since   Aug.  7, 2026
 *  version Aug.  7, 2026
 * @version Nov. 27, 2026
 * @author  ASAMI, Tomoharu
 */
final class CozyCarPublicationCoordinateSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  "CAR publication coordinate projection" should {
    "derive archive and warehouse destination from the admitted shared release coordinate" in {
      Given("canonical project metadata with compatibility publication names omitted")
      val metadata = CozyProjectConfig.parse(Seq(
        "project:",
        "  namespace: org.alpha.textus",
        "  id: Shared",
        "  component:",
        "    version: 0.6.0-SNAPSHOT"
      ))
      val target = file("target/sbt-cozy-test/work/cozy-car-publication/publication")
      val warehouse = file("target/sbt-cozy-test/work/cozy-car-publication/warehouse")

      When("the pure CAR publication projection is evaluated")
      val projection = CarPublicationCoordinate._project(metadata, "3", target, warehouse)

      Then("archive, transport artifact, release, and result destination are canonical")
      projection.release._maven_release_key shouldBe "org.alpha.textus:textus-shared:0.6.0-SNAPSHOT"
      projection.archive.getPath.replace('\\', '/') should endWith("target/sbt-cozy-test/work/cozy-car-publication/publication/textus-shared-0.6.0-SNAPSHOT.car")
      projection.destination.getPath.replace('\\', '/') should endWith(
        "target/sbt-cozy-test/work/cozy-car-publication/warehouse/repository/car/org/alpha/textus/textus-shared/0.6.0-SNAPSHOT/textus-shared-0.6.0-SNAPSHOT.car"
      )
    }

    "retain standard and local CAR version diagnostics for projected coordinates" in {
      Given("project metadata for a SNAPSHOT standard publication and a release local publication")
      val snapshotmetadata = CozyProjectConfig.parse(Seq(
        "project:",
        "  namespace: org.alpha.textus",
        "  id: Shared",
        "  component:",
        "    version: 0.6.0-SNAPSHOT"
      ))
      val releasemetadata = CozyProjectConfig.parse(Seq(
        "project:",
        "  namespace: org.alpha.textus",
        "  id: Shared",
        "  component:",
        "    version: 0.6.0"
      ))

      When("the admitted publication releases are checked by their respective CAR publication guards")
      val snapshot = CarPublicationCoordinate._project(snapshotmetadata, "3", file("target/sbt-cozy-test/work/cozy-car-publication/snapshot"), file("target/sbt-cozy-test/work/cozy-car-publication/warehouse"))
      val release = CarPublicationCoordinate._project(releasemetadata, "3", file("target/sbt-cozy-test/work/cozy-car-publication/release"), file("target/sbt-cozy-test/work/cozy-car-publication/local-warehouse"))
      val standarderror = intercept[RuntimeException] {
        CozyPlugin.validatePublishVersion(snapshot.release._release, "cozyPublishCar", expectsnapshot = false)
      }
      val localerror = intercept[RuntimeException] {
        CozyPlugin.validatePublishVersion(release.release._release, "cozyPublishLocalCar", expectsnapshot = true)
      }

      Then("the standard and local publication guards retain their stable diagnostics")
      standarderror.getMessage shouldBe "[sbt-cozy] cozyPublishCar rejects SNAPSHOT version '0.6.0-SNAPSHOT'; use cozyPublishLocalCar/cozyPublishLocalSar during SNAPSHOT development"
      localerror.getMessage shouldBe "[sbt-cozy] cozyPublishLocalCar requires a SNAPSHOT version; release version '0.6.0' must use cozyPublishCar/cozyPublishSar"
    }

    "publish evidence for the selected producer coordinates and warehouse" in {
      Given("a native scoped producer envelope and a Phase warehouse outside the CAR build")
      val temp = Files.createTempDirectory("cozy-scoped-car-").toRealPath()
      try {
        val build = Files.createDirectory(temp.resolve("producer"))
        val owner = Files.createDirectory(temp.resolve("phase"))
        val repository = Files.createDirectories(owner.resolve("warehouse/repository"))
        val staging = Files.createDirectory(owner.resolve("staging"))
        val result = staging.resolve("result.json")
        val coordinate = Json.obj(
          "organization" -> Json.fromString("org.alpha.textus"),
          "module" -> Json.fromString("textus-shared"),
          "version" -> Json.fromString("0.6.0-SNAPSHOT")
        )
        val selectionfile = staging.resolve("selection.json")
        val adapter = Json.obj(
          "schema" -> Json.fromString("sbt-cozy.development-car.v1"),
          "buildRoot" -> Json.fromString(build.toString),
          "ownerRoot" -> Json.fromString(owner.toString),
          "coordinate" -> coordinate,
          "resultFile" -> Json.fromString(result.toString)
        )
        val envelope = Json.obj(
          "schema" -> Json.fromString("cncf.scoped-sbt-input.v1"),
          "kind" -> Json.fromString("producer"),
          "component" -> Json.fromString("SmWorkflow"),
          "buildWorkspace" -> Json.fromString("lake-build"),
          "ownerWorkspace" -> Json.fromString("curator-phase3"),
          "scope" -> Json.fromString("phase-3"),
          "selection" -> Json.fromString("local-worktree"),
          "publication" -> Json.fromString("lake-publication"),
          "repository" -> Json.fromString("warehouse/repository"),
          "staging" -> Json.fromString("staging"),
          "cozyArtifact" -> adapter
        )
        Files.write(selectionfile, envelope.noSpaces.getBytes(UTF_8))
        val metadata = CozyProjectConfig.parse(Seq(
          "project:",
          "  namespace: org.alpha.textus",
          "  id: Shared",
          "  component:",
          "    version: 0.6.0-SNAPSHOT"
        ))
        val selection = CozyDevelopmentArtifactOverlay.readSelection(selectionfile.toFile, build.toFile) match {
          case input: CozyDevelopmentArtifactOverlay.CarSelection => input
          case other => fail("expected scoped CAR input, got " + other)
        }
        val projected = CarPublicationCoordinate._project(metadata, "3", build.resolve("target").toFile, selection.warehouse)

        When("the producer admits the coordinate and records the archive produced at the selected location")
        CozyDevelopmentArtifactOverlay.admitCar(selection, projected.release)
        val archive = projected.destination.toPath
        Files.createDirectories(archive.getParent)
        Files.write(archive, Array[Byte](1, 2, 3))
        CozyDevelopmentArtifactOverlay.recordCar(selection, projected.destination)

        Then("the result names the actual private archive and the original selection")
        archive.startsWith(repository) shouldBe true
        val receipt = parse(new String(Files.readAllBytes(result), UTF_8)).fold(error => fail(error.message), identity).hcursor
        receipt.get[String]("owner") shouldBe Right("curator-phase3")
        receipt.get[String]("scope") shouldBe Right("phase-3")
        receipt.get[String]("publication") shouldBe Right("lake-publication")
        receipt.get[String]("selection") shouldBe Right("local-worktree")
        receipt.get[Json]("coordinate") shouldBe Right(coordinate)
        receipt.get[String]("archive") shouldBe Right(archive.toString)
        receipt.get[Long]("bytes") shouldBe Right(3L)
      } finally IO.delete(temp.toFile)
    }

    "preserve SAR publication task routing" in {
      Given("the existing SAR packaging kind")

      When("standard publication labels are selected")
      val release = CozyPlugin.publishTaskLabel("sar", local = false)
      val local = CozyPlugin.publishTaskLabel("sar", local = true)

      Then("CAR coordinate projection has not replaced SAR publication semantics")
      release shouldBe "cozyPublishSar"
      local shouldBe "cozyPublishLocalSar"
    }
  }
}
