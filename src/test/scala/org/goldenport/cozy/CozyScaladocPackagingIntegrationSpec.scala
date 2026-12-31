package org.goldenport.cozy

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.Comparator
import java.util.concurrent.TimeUnit
import java.util.zip.{ZipEntry, ZipFile, ZipOutputStream}

import scala.collection.JavaConverters._

import io.circe.Json
import io.circe.parser.parse

import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * @since   Aug. 25, 2026
 * @version Dec.  3, 2026
 * @author  ASAMI, Tomoharu
 */
final class CozyScaladocPackagingIntegrationSpec
    extends AnyWordSpec
    with Matchers
    with GivenWhenThen {
  private val _component_namespace = "org.example.fixture"
  private val _component_id = "ComponentScaladocPackaging"
  private val _component_artifact = "fixture-component-scaladoc-packaging"
  private val _component_qualified_identity = s"${_component_namespace}.${_component_id}"

  "Current Cozy Scaladoc packaging bridge" should {
    "keep the primary CAR free of ScalaDoc and transport staging only into its declared Documentation child" in {
      val classpath = _production_classpath
      val cozyversion = _pair_string("cozy", "coordinate").split(":").last
      val cncfversion = _pair_string("cncf", "coordinate").split(":").last
      val runtimejar = _pair_artifact("cncf", "jar")

      _with_temp_dir("sbt-cozy-scaladoc-packaging") { projectroot =>
        Given("the verified immutable Cozy/CNCF production pair and a minimal CAR project with public Scaladoc staging")
        _verify_cozy_version(projectroot, classpath, cozyversion)
        val delegatecommand = CozyIntegrationRuntime.delegateCommand(classpath)
        val componentversion = "0.0.1-SNAPSHOT"
        _write(
          projectroot.resolve("src/main/scala/fixture/PublicApi.scala"),
          "package fixture\nfinal class PublicApi\n"
        )
        _write(
          projectroot.resolve("project.yaml"),
          _project_yaml(cozyversion, cncfversion, componentversion)
        )
        _write(
          projectroot.resolve("src/main/car/abi-manifest.json"),
          _abi_manifest(componentversion)
        )
        val mainjar = _write_zip(
          projectroot.resolve("target/sample.jar"),
          "sample.txt",
          "sample\n"
        )
        val staging = _write_scaladoc_staging(projectroot)
        val archive = projectroot.resolve(s"target/${_component_artifact}-${componentversion}.car")
        val abimanifestoutput = projectroot.resolve("target/cozy/abi-manifest.json")

        When("sbt-cozy sends the staged directory to current Cozy through the packaging bridge")
        CozySbtBridge.packageCar(
          archive = archive.toFile,
          mainjar = mainjar.toFile,
          libjars = Seq(runtimejar.toFile),
          spijars = Seq.empty,
          componentapidescriptor = None,
          modelmetadata = Seq.empty,
          abimanifestoutput = abimanifestoutput.toFile,
          projectdir = projectroot.toFile,
          name = _component_artifact,
          version = componentversion,
          component = _component_qualified_identity,
          extensions = Map.empty,
          config = Map.empty,
          basedir = projectroot.toFile,
          delegateprojectdir = None,
          delegatecommand = delegatecommand,
          log = sbt.util.Logger.Null,
          scaladocdir = Some(staging.toFile)
        )

        Then("the primary CAR contains no ScalaDoc payload even when the legacy caller supplies a valid stage")
        _zip_entries(archive).exists(_.contains("scaladoc")) shouldBe false

        val childroot = projectroot.resolve("documentation")
        val childid = "ComponentScaladocDocumentation"
        _write(childroot.resolve("project.yaml"),
          _project_yaml(cozyversion, cncfversion, componentversion).replace(_component_id, childid))
        _write(childroot.resolve("src/main/car/abi-manifest.json"),
          _abi_manifest(componentversion).replace(_component_id, childid))
        val composition = _write(projectroot.resolve("composition.json"), _composition(componentversion, childid))
        val childarchive = childroot.resolve("target/documentation.car")
        When("the same bridge passes the existing composition and exact Documentation child identity to Cozy")
        CozySbtBridge.packageCar(
          archive = childarchive.toFile, mainjar = mainjar.toFile, libjars = Seq(runtimejar.toFile),
          spijars = Seq.empty, componentapidescriptor = None, modelmetadata = Seq.empty,
          abimanifestoutput = childroot.resolve("target/cozy/abi-manifest.json").toFile,
          projectdir = childroot.toFile, name = "fixture-component-scaladoc-documentation",
          version = componentversion, component = s"${_component_namespace}.$childid",
          extensions = Map.empty, config = Map.empty, basedir = childroot.toFile,
          delegateprojectdir = None, delegatecommand = delegatecommand, log = sbt.util.Logger.Null,
          scaladocdir = Some(staging.toFile), composition = Some(composition.toFile)
        )
        Then("only the Documentation child contains exactly the staged public bytes under its declared resource path")
        val prefix = "payload/documentation/scaladoc/"
        val stagedentries = _scaladoc_entries(staging)
        _zip_entries(childarchive).filter(_.startsWith(prefix)) shouldBe
          (stagedentries.map(prefix + _).toSet + (prefix + "scaladoc-manifest.json"))
        stagedentries.foreach { path =>
          _zip_bytes(childarchive, prefix + path).toVector shouldBe
            Files.readAllBytes(staging.resolve(path)).toVector
        }
        _zip_bytes(childarchive, prefix + "scaladoc-manifest.json").toVector shouldBe
          Files.readAllBytes(staging.resolve("scaladoc-manifest.json")).toVector
        stagedentries should contain allOf ("index.html", "index.js")
        stagedentries should not contain "src-html/PublicApi.scala.html"
        Files.readString(staging.resolve("index.js"), StandardCharsets.UTF_8) should not include "source"

        When("the caller instead supplies a composition whose Documentation identity differs")
        _write(composition, _composition(componentversion, "OtherDocumentation"))
        val rejectedarchive = childroot.resolve("target/rejected.car")
        val error = intercept[RuntimeException] {
          CozySbtBridge.packageCar(
            archive = rejectedarchive.toFile, mainjar = mainjar.toFile, libjars = Seq(runtimejar.toFile),
            spijars = Seq.empty, componentapidescriptor = None, modelmetadata = Seq.empty,
            abimanifestoutput = childroot.resolve("target/cozy/rejected-abi.json").toFile,
            projectdir = childroot.toFile, name = "fixture-component-scaladoc-documentation",
            version = componentversion, component = s"${_component_namespace}.$childid",
            extensions = Map.empty, config = Map.empty, basedir = childroot.toFile,
            delegateprojectdir = None, delegatecommand = delegatecommand, log = sbt.util.Logger.Null,
            scaladocdir = Some(staging.toFile), composition = Some(composition.toFile)
          )
        }
        Then("the existing producer rejects the mismatched child without creating its archive")
        error.getMessage should include("Documentation child")
        Files.exists(rejectedarchive) shouldBe false
      }
    }

    "exercise ordinary sbt archive and local delivery tasks without evaluating omitted doc tasks, and generate real production documentation only on opt-in" in {
      Given("the actual compiled plugin and selected S86.1 Cozy runtime")
      val classpath = _production_classpath
      val cozyversion = _pair_string("cozy", "coordinate").split(":").last
      val cncfversion = _pair_string("cncf", "coordinate").split(":").last
      val runtimejar = _pair_artifact("cncf", "jar")
      val pluginclasspath = sys.props.getOrElse("cozy.overlay.test.classpath", fail("compiled plugin classpath is required"))
      val evidenceroot = Files.createDirectories(Path.of("target/scaladoc-qualification").toAbsolutePath)
      val root = Files.createTempDirectory(evidenceroot, "ordinary-tasks-")
      info(s"ScalaDoc task qualification artifacts and logs: $root")
      _plugin_classpath(root, pluginclasspath)
      _write(root.resolve("project/build.properties"), "sbt.version=1.11.7\n")
      _write(root.resolve("cozy-runtime-classpath.txt"), classpath)
      _verify_cozy_version(root, classpath, cozyversion)
      val childid = "ComponentScaladocDocumentation"
      Files.createDirectories(root.resolve("runtime"))
      Files.copy(runtimejar, root.resolve("runtime/goldenport-cncf_3.jar"))
      _write(root.resolve("composition.json"), _composition("0.1.0", childid))
      Vector("development", "production", "primary", "documentation").foreach { name =>
        val id = if (name == "documentation") childid else _component_id
        val artifact = if (name == "documentation") "fixture-component-scaladoc-documentation" else _component_artifact
        val version = if (name == "development") "0.1.0-SNAPSHOT" else "0.1.0"
        val project = root.resolve(name)
        val catalogsource = s"src/main/catalog-source/$artifact.cml"
        val publicationmetadata = if (name == "development" || name == "production") {
          // Handwritten Scala projects still publish ordinary CML catalog sidecars.
          // Keep this outside src/main/cozy, which identifies generated projects.
          _write(project.resolve(catalogsource), s"# COMPONENT\n\n## $id\n")
          s"cml:\n  source: $catalogsource\n"
        } else ""
        _write(project.resolve("project.yaml"),
          _project_yaml(cozyversion, cncfversion, version).replace(_component_id, id).replace(_component_artifact, artifact) + publicationmetadata)
        _write(project.resolve("src/main/car/abi-manifest.json"), _abi_manifest(version).replace(_component_id, id))
        _write(project.resolve("src/main/scala/fixture/PublicApi.scala"),
          "package fixture\n/** Public production documentation. */\nfinal class PublicApi {\n  /** Greet the caller. */\n  def greet: String = \"hello\"\n}\n")
        // A stale, invalid stage must not be read by omitted modes.
        if (name == "development" || name == "production")
          _write(project.resolve("target/cozy/scaladoc/scaladoc-manifest.json"), "unused invalid stage")
      }
      _write(root.resolve("build.sbt"), _ordinary_build)

      When("normal compile, package, CAR aliases and publishLocal run for development, followed by default production publication into a fixture-only warehouse and opted-in CARs")
      val log = root.resolve("ordinary-tasks.log")
      _run_sbt(root, log, Vector(
        "development/compile", "development/packageBin", "development/cozyBuildCar", "development/cozyBuildCAR",
        "development/publishLocal", "production/cozyBuildCar", "production/cozyBuildCAR", "production/publish"))

      Then("omitted modes produce no HTML or doc JAR and retain source comments, while their real primary CARs have no generated documentation")
      Vector("development", "production").foreach { name =>
        val project = root.resolve(name)
        _files(project.resolve("target")).exists(path => path.toString.endsWith("-javadoc.jar") || path.getFileName.toString == "index.html") shouldBe false
        Files.readString(project.resolve("src/main/scala/fixture/PublicApi.scala")) should include("/** Public production documentation. */")
        _zip_entries(_car(project)).exists(_.contains("scaladoc")) shouldBe false
      }
      val localcars = _files(root.resolve("warehouse")).filter(_.toString.endsWith(".car"))
      localcars.size shouldBe 1
      val published = _files(root.resolve("production-warehouse")).filter(_.toString.endsWith(".car"))
      published.size shouldBe 1
      _zip_entries(published.head).exists(_.contains("scaladoc")) shouldBe false
      And("ordinary omitted builds and publication do not create the optional Documentation child")
      (localcars ++ published).exists(_.getFileName.toString.contains("documentation")) shouldBe false
      Vector("documentation", "primary").foreach { name =>
        val target = root.resolve(name).resolve("target")
        val outputs = if (Files.isDirectory(target)) _files(target) else Vector.empty
        outputs.exists { path =>
          val filename = path.getFileName.toString
          filename.endsWith(".car") || filename.endsWith("-javadoc.jar") || filename == "index.html"
        } shouldBe false
      }

      When("production explicitly opts in for the primary CAR and the declared version-matched Documentation child")
      _run_sbt(root, log, Vector("primary/cozyBuildCar", "documentation/cozyBuildCar"))
      Then("the opted-in primary CAR still contains no generated documentation")
      _zip_entries(_car(root.resolve("primary"))).exists(_.contains("scaladoc")) shouldBe false

      And("opt-in produces ordinary ScalaDoc HTML and a doc JAR and the matching child retains its actual recursively linked assets")
      Vector("primary", "documentation").foreach { name =>
        val jars = _files(root.resolve(name).resolve("target")).filter(_.toString.endsWith("-javadoc.jar"))
        jars.size shouldBe 1
        _zip_entries(jars.head) should contain("index.html")
      }
      val stage = root.resolve("documentation/target/cozy/scaladoc")
      val archive = _car(root.resolve("documentation"))
      val prefix = "payload/documentation/scaladoc/"
      val staged = _scaladoc_entries(stage)
      staged should contain("index.html")
      staged.exists(_.endsWith("PublicApi.html")) shouldBe true
      staged.exists(path => path.endsWith(".js")) shouldBe true
      staged.exists(path => path.endsWith(".css")) shouldBe true
      _zip_entries(archive).filter(_.startsWith(prefix)) shouldBe
        (staged.map(prefix + _).toSet + (prefix + "scaladoc-manifest.json"))
      staged.foreach { path =>
        _zip_bytes(archive, prefix + path).toVector shouldBe Files.readAllBytes(stage.resolve(path)).toVector
      }
      val publicpage = staged.find(_.endsWith("PublicApi.html")).get
      Files.readString(stage.resolve(publicpage)) should include("Public production documentation.")
      _require_local_links(stage, Vector("index.html", publicpage))
      _zip_bytes(archive, prefix + "scaladoc-manifest.json").toVector shouldBe Files.readAllBytes(stage.resolve("scaladoc-manifest.json")).toVector
    }
  }

  private lazy val _production_pair: Json = {
    val path = Path.of(sys.props.getOrElse("cozy.integration.production.pair",
      fail("Set -Dcozy.integration.production.pair to the verified immutable Cozy/CNCF pair manifest")))
    parse(Files.readString(path, StandardCharsets.UTF_8)).fold(
      error => fail(s"Invalid production pair manifest $path: $error"), identity)
  }

  private def _pair_string(keys: String*): String = {
    val cursor = keys.foldLeft(_production_pair.hcursor)((current, key) => current.downField(key).success.getOrElse(
      fail(s"Production pair manifest lacks ${keys.mkString(".")}")))
    cursor.as[String].fold(error => fail(s"Invalid production pair ${keys.mkString(".")}: $error"), identity)
  }

  private def _require_digest(path: Path, expected: String): Unit = {
    Files.isRegularFile(path) shouldBe true
    val digest = MessageDigest.getInstance("SHA-256")
    val input = Files.newInputStream(path)
    try {
      val buffer = new Array[Byte](65536)
      var count = input.read(buffer)
      while (count != -1) {
        digest.update(buffer, 0, count)
        count = input.read(buffer)
      }
    } finally input.close()
    withClue(s"Verified production pair artifact $path: ") {
      digest.digest().map(byte => f"${byte & 0xff}%02x").mkString shouldBe expected
    }
  }

  private def _pair_artifact(component: String, kind: String): Path = {
    val path = Path.of(_pair_string(component, kind, "path")).toAbsolutePath.normalize()
    _require_digest(path, _pair_string(component, kind, "sha256"))
    path
  }

  private lazy val _production_classpath: String = {
    val classpathfile = Path.of(_pair_string("cozy", "classpath"))
    _require_digest(classpathfile, _pair_string("cozy", "classpathSha256"))
    val classpath = Files.readString(classpathfile, StandardCharsets.UTF_8).trim
    val cozyjar = _pair_artifact("cozy", "jar")
    _pair_artifact("cozy", "pom")
    _pair_artifact("cncf", "pom")
    _pair_string("cozy", "coordinate") should startWith("org.simplemodeling:cozy_2.12:")
    _pair_string("cncf", "coordinate") should startWith("org.goldenport:goldenport-cncf_3:")
    Vector("cozy", "cncf").foreach { component =>
      _pair_string(component, "coordinate") should not include "SNAPSHOT"
    }
    val entries = classpath.split(java.io.File.pathSeparator).toVector.map(value => Path.of(value).toAbsolutePath.normalize())
    entries.foreach(path => Files.isRegularFile(path) shouldBe true)
    entries.filter(path => _zip_entries(path).contains("org/simplemodeling/cozy/BuildInfo.class")) shouldBe Vector(cozyjar)
    val runtimejar = _pair_artifact("cncf", "jar")
    val descriptor = new String(_zip_bytes(runtimejar, "META-INF/cncf/runtime.yaml"), StandardCharsets.UTF_8)
    descriptor should include(s"version: ${_pair_string("cncf", "coordinate").split(":").last}")
    descriptor should include(s"module: ${_pair_string("cncf", "coordinate")}")
    _zip_entries(runtimejar) should contain("org/goldenport/cncf/CncfBuildInfo.class")
    classpath
  }

  private def _verify_cozy_version(root: Path, classpath: String, version: String): Unit = {
    val log = root.resolve("cozy-version.log")
    val process = new ProcessBuilder("java", "-cp", classpath, "cozy.Cozy", "version")
      .directory(root.toFile).redirectErrorStream(true).redirectOutput(log.toFile).start()
    val ended = process.waitFor(1, TimeUnit.MINUTES)
    if (!ended) {
      process.destroyForcibly()
      process.waitFor()
    }
    withClue(s"Selected Cozy BuildInfo version; see $log: ") {
      ended shouldBe true
      process.exitValue() shouldBe 0
      Files.readAllLines(log, StandardCharsets.UTF_8).asScala should contain(s"cozy $version")
    }
  }

  private def _run_sbt(root: Path, log: Path, commands: Vector[String]): Unit = {
    _write(root.resolve("ordinary-tasks-commands.txt"),
      (if (Files.exists(root.resolve("ordinary-tasks-commands.txt")))
        Files.readString(root.resolve("ordinary-tasks-commands.txt")) else "") + commands.mkString("\n") + "\n")
    val process = new ProcessBuilder((Vector("sbt", "-batch") ++ commands): _*)
      .directory(root.toFile).redirectErrorStream(true)
      .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile)).start()
    val ended = process.waitFor(8, TimeUnit.MINUTES)
    if (!ended) {
      process.destroyForcibly()
      process.waitFor()
    }
    withClue(s"See retained log $log: ") {
      ended shouldBe true
      process.exitValue() shouldBe 0
    }
  }

  private def _ordinary_build: String = {
    val catalogargs = CozyIntegrationRuntime.catalogArguments.map(_quoted).mkString("Seq[String](", ", ", ")")
    s"""import org.goldenport.cozy.CozyPlugin.autoImport._
       |import org.goldenport.cozy.CozyProjectIdentityContract
       |def common = Seq(
       |  organization := "org.example.fixture", scalaVersion := "3.3.8",
       |  version := cozyProjectMetadata.value.value("project.component.version").get,
       |  cozyManifestMetadata := CozyProjectIdentityContract.requireAdmitted(
       |    cozyProjectMetadata.value,
       |    scalaBinaryVersion.value
       |  ).manifestMetadata,
       |  Compile / sourceGenerators := Seq.empty,
       |  Compile / unmanagedJars += Attributed.blank((ThisBuild / baseDirectory).value / "runtime/goldenport-cncf_3.jar"),
       |  cozyDelegateCommand := Seq("java", "-cp", IO.read((ThisBuild / baseDirectory).value / "cozy-runtime-classpath.txt").trim, "cozy.Cozy") ++ $catalogargs,
       |  cozyDelegateProjectDir := None,
       |  cozyLocalWarehouseDir := (ThisBuild / baseDirectory).value / "warehouse",
       |  cozyWarehouseDir := (ThisBuild / baseDirectory).value / "production-warehouse"
       |)
       |def omitted = Seq(
       |  Compile / doc := sys.error("OMITTED DOC TASK EXECUTED"),
       |  Compile / packageDoc := sys.error("OMITTED DOC JAR TASK EXECUTED"),
       |  cozyDocumentationComposition := Some(baseDirectory.value / "missing-unused-composition.json")
       |)
       |lazy val development = (project in file("development")).enablePlugins(org.goldenport.cozy.CozyPlugin).settings(common).settings(omitted)
       |lazy val production = (project in file("production")).enablePlugins(org.goldenport.cozy.CozyPlugin).settings(common).settings(omitted)
       |lazy val primary = (project in file("primary")).enablePlugins(org.goldenport.cozy.CozyPlugin).settings(common).settings(cozyProductionScaladoc := true)
       |lazy val documentation = (project in file("documentation")).enablePlugins(org.goldenport.cozy.CozyPlugin).settings(common).settings(
       |  cozyProductionScaladoc := true,
       |  cozyDocumentationComposition := Some((ThisBuild / baseDirectory).value / "composition.json")
       |)
       |lazy val root = (project in file("."))
       |""".stripMargin
  }

  private def _plugin_classpath(root: Path, classpath: String): Unit = {
    val lib = Files.createDirectories(root.resolve("project/lib"))
    classpath.split(java.io.File.pathSeparator).toVector.map(Path.of(_)).zipWithIndex.foreach {
      case (entry, index) if Files.isDirectory(entry) =>
        val output = new ZipOutputStream(Files.newOutputStream(lib.resolve(s"classpath-$index.jar")))
        val stream = Files.walk(entry)
        try stream.iterator.asScala.filter(Files.isRegularFile(_)).foreach { path =>
          output.putNextEntry(new ZipEntry(entry.relativize(path).toString.replace('\\', '/')))
          Files.copy(path, output)
          output.closeEntry()
        } finally { stream.close(); output.close() }
      case (entry, index) => Files.copy(entry, lib.resolve(s"classpath-$index.jar"))
    }
  }

  private def _files(path: Path): Vector[Path] = {
    val stream = Files.walk(path)
    try stream.iterator.asScala.filter(Files.isRegularFile(_)).toVector
    finally stream.close()
  }

  private def _car(project: Path): Path = {
    val cars = _files(project.resolve("target")).filter(_.toString.endsWith(".car"))
    cars.size shouldBe 1
    cars.head
  }

  private def _quoted(text: String): String =
    "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

  private def _require_local_links(stage: Path, pages: Vector[String]): Unit = {
    val link = "(?:href|src)=[\"']([^\"']+)[\"']".r
    pages.foreach { page =>
      val html = stage.resolve(page)
      val links = link.findAllMatchIn(Files.readString(html)).map(_.group(1)).filterNot { value =>
        value.startsWith("#") || value.startsWith("//") || value.matches("^[A-Za-z][A-Za-z0-9+.-]*:.*")
      }.map(_.takeWhile(character => character != '#' && character != '?')).filter(_.nonEmpty).toVector
      links.nonEmpty shouldBe true
      links.foreach { value =>
        val selected = html.getParent.resolve(java.net.URLDecoder.decode(value, "UTF-8")).normalize()
        withClue(s"$page link $value: ") {
          selected.startsWith(stage) shouldBe true
          val resource = if (Files.isDirectory(selected)) selected.resolve("index.html") else selected
          Files.isRegularFile(resource) shouldBe true
        }
      }
    }
  }

  private def _composition(version: String, childid: String): String = {
    def _car_(classification: String, id: String): String =
      s"""{"classification":"$classification","artifact":{"coordinate":"org.example:fixture-car:$version","repository":"https://example.test/releases","physicalPath":"input/$id.car"},"provenance":{"logicalSource":"git:fixture","physicalSource":"build:fixture","physicalPath":"src/$id"}}"""
    s"""{"schema":"cncf.component-subcomponent-composition.v1","membershipKind":"parent-child","parent":{"componentId":"${_component_qualified_identity}","logicalRelease":"$version","primaryCar":${_car_("primary", _component_id)}},"members":[{"componentId":"${_component_namespace}.$childid","logicalRelease":"$version","required":false,"role":"Documentation","implementationTechnology":"CAR","logicalResource":"https://example.test/documentation","logicalPath":"documentation/scaladoc/index.html","subcomponentCar":${_car_("subcomponent", childid)},"payload":{"authoritative":false,"executable":false},"authorization":{"state":"not-granted"},"integrity":{"state":"verified"},"availability":{"state":"available"},"deployment":{"platform":"external-platform","mode":"external","requiresExplicitPlatformAction":true,"authority":{"activation":false,"operation":false,"mcp":false,"disclosure":false,"deployment":false}},"access":{"visibility":"public"},"disclosure":{"mode":"metadata-only"},"license":{"spdx":"Apache-2.0"},"media":{"type":"application/vnd.cozy.car"},"profile":{"id":"phase86"}}]}"""
  }

  private def _project_yaml(
    cozyversion: String,
    cncfversion: String,
    componentversion: String
  ): String =
    s"""project:
       |  namespace: ${_component_namespace}
       |  id: ${_component_id}
       |  kind: car
       |  name: ${_component_artifact}
       |  component:
       |    version: $componentversion
       |build:
       |  cozyVersion: $cozyversion
       |  dependencies:
       |    compile:
       |      - org.goldenport::goldenport-cncf:$cncfversion
       |packaging:
       |  kind: car
       |  car:
       |    manifest_metadata:
       |      component: ${_component_qualified_identity}
       |      namespace: ${_component_namespace}
       |      id: ${_component_id}
       |      qualifiedIdentity: ${_component_qualified_identity}
       |    runtime:
       |      cncf:
       |        minimum: $cncfversion
       |        excluded: []
       |        tested:
       |          - $cncfversion
       |""".stripMargin

  private def _abi_manifest(componentversion: String): String =
    s"""{
       |  "format": "cozy.car.abi-manifest.v2",
       |  "component": {
       |    "namespace": "${_component_namespace}",
       |    "id": "${_component_id}",
       |    "version": "$componentversion"
       |  },
       |  "abi": {
       |    "version": 1,
       |    "exports": {
       |      "components": [
       |        {
       |          "namespace": "${_component_namespace}",
       |          "id": "${_component_id}"
       |        }
       |      ],
       |      "operations": [],
       |      "entities": []
       |    },
       |    "dependencies": []
       |  }
       |}
       |""".stripMargin

  private def _write_scaladoc_staging(projectroot: Path): Path = {
    val documentation = projectroot.resolve("target/generated-scaladoc")
    val staging = projectroot.resolve("target/cozy/scaladoc")
    _write(documentation.resolve("index.html"), "<html><body>PublicApi</body></html>")
    _write(documentation.resolve("index.js"), "window.searchIndex = ['PublicApi']")
    CozyScaladocArchive.stage(documentation.toFile, staging.toFile)
    staging
  }

  private def _scaladoc_entries(staging: Path): Vector[String] = {
    val stream = Files.walk(staging)
    try {
      stream.iterator().asScala.toVector.collect {
        case path if Files.isRegularFile(path) && path.getFileName.toString != "scaladoc-manifest.json" =>
          staging.relativize(path).toString.replace('\\', '/')
      }.sorted
    } finally stream.close()
  }

  private def _write(path: Path, content: String): Path = {
    Option(path.getParent).foreach(Files.createDirectories(_))
    Files.writeString(path, content, StandardCharsets.UTF_8)
    path.toAbsolutePath.normalize()
  }

  private def _write_zip(path: Path, entryname: String, content: String): Path = {
    Option(path.getParent).foreach(Files.createDirectories(_))
    val output = new ZipOutputStream(Files.newOutputStream(path))
    try {
      output.putNextEntry(new ZipEntry(entryname))
      output.write(content.getBytes(StandardCharsets.UTF_8))
      output.closeEntry()
    } finally output.close()
    path.toAbsolutePath.normalize()
  }

  private def _zip_entries(path: Path): Set[String] = {
    val zip = new ZipFile(path.toFile)
    try zip.entries.asScala.map(_.getName).toSet
    finally zip.close()
  }

  private def _zip_bytes(path: Path, entryname: String): Array[Byte] = {
    val zip = new ZipFile(path.toFile)
    try {
      val entry = Option(zip.getEntry(entryname)).getOrElse(fail(s"missing ZIP entry: $entryname"))
      val input = zip.getInputStream(entry)
      try input.readAllBytes()
      finally input.close()
    } finally zip.close()
  }

  private def _with_temp_dir[A](prefix: String)(body: Path => A): A = {
    val directory = Files.createTempDirectory(prefix)
    try body(directory)
    finally {
      val stream = Files.walk(directory)
      try stream.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
      finally stream.close()
    }
  }
}
