package org.goldenport.cozy

import sbt._
import sbt.Keys._

/*
 * Explicit opt-in for task-private development artifact selection.
 * @since   Nov. 12, 2026
 * @version Nov. 27, 2026
 */
object CozyDevelopmentArtifactsPlugin extends AutoPlugin {
  object autoImport {
    val cozyDevelopmentModules = settingKey[Seq[ModuleID]]("Original direct and transitive modules expected by the development selection")
    val cozyDevelopmentProjectReferences = settingKey[Option[Seq[CozyDevelopmentArtifactOverlay.ProjectReference]]](
      "Explicit consumer ProjectRefs and configurations; None retains standalone selection semantics")
    val smDevelopmentArtifactPublish = taskKey[File]("Publish the explicitly selected development artifact to its private artifact repository")

    def cozyDevelopmentDependency(module: ModuleID): Def.Initialize[ModuleID] = Def.setting {
      val input = _selection.value
      val fullversion = scalaVersion.value
      val binaryversion = scalaBinaryVersion.value
      input.fold(module)(value => CozyDevelopmentArtifactOverlay.selectDependency(
        module, value.mappings, fullversion, binaryversion))
    }
  }
  import autoImport._

  private val _scoped_selection =
    SettingKey[Option[CozyDevelopmentArtifactOverlay.ScopedSelection]]("cozyScopedArtifactSelection", "Exact scoped artifact input")
  private[cozy] val _selection =
    SettingKey[Option[CozyDevelopmentArtifactOverlay.Input]]("cozyDevelopmentSelection", "Explicit development JAR input")
  private[cozy] val _car_selection =
    SettingKey[Option[CozyDevelopmentArtifactOverlay.CarSelection]]("cozyScopedCarSelection", "Explicit scoped CAR producer input")
  private[cozy] val _publish_scoped_car =
    TaskKey[File]("cozyPublishScopedCar", "Publish CAR to the selected private warehouse")
  private val _checkcompile = TaskKey[Unit]("cozyDevelopmentCheckCompile", "Validate effective Compile selection before compilation")
  private val _checktest = TaskKey[Unit]("cozyDevelopmentCheckTest", "Validate effective Test selection before test execution")
  private val _projectorigins = TaskKey[Vector[CozyDevelopmentArtifactOverlay.ProjectOrigin]](
    "cozyDevelopmentProjectOrigins", "Actual products of explicitly admitted consumer projects")
  private def _check_project_references(input: CozyDevelopmentArtifactOverlay.Input,
    project: ResolvedProject, build: java.net.URI,
    declarations: Option[Seq[CozyDevelopmentArtifactOverlay.ProjectReference]] = None): Unit = {
    if (input.kind == "consumer" && declarations.nonEmpty) {
      CozyDevelopmentArtifactOverlay.validateProjectReferences(project, declarations.get)
      return
    }
    val declared = input.producers.map(_.project).toSet
    val allowed = input.kind == "producer" && declared.nonEmpty && project.dependencies.forall { dependency =>
      dependency.project.build == build && declared.contains(dependency.project.project)
    }
    if (project.dependencies.nonEmpty && !allowed)
      sys.error("[sbt-cozy artifact] project references must belong to the declared producer set")
  }
  private def _consumer_input(input: CozyDevelopmentArtifactOverlay.Input, expected: Seq[ModuleID],
    declarations: Option[Seq[CozyDevelopmentArtifactOverlay.ProjectReference]], fullversion: String,
    binaryversion: String): CozyDevelopmentArtifactOverlay.Input =
    if (input.kind == "consumer" && declarations.nonEmpty)
      CozyDevelopmentArtifactOverlay.consumerInput(input, expected, fullversion, binaryversion)
    else input

  private def _entries(classpath: Seq[Attributed[File]]): Seq[CozyDevelopmentArtifactOverlay.ClasspathEntry] =
    classpath.map(entry => CozyDevelopmentArtifactOverlay.ClasspathEntry(entry.data, entry.get(moduleID.key).map(module =>
      CozyDevelopmentArtifactOverlay.Coordinate(module.organization, module.name, module.revision))))

  private def _check_classpath(input: CozyDevelopmentArtifactOverlay.Input, report: UpdateReport,
    classpath: Seq[Attributed[File]], configuration: String, strict: Boolean): Unit = {
    if (strict) _entries(classpath).foreach { entry =>
      entry.module.foreach { module =>
        input.mappings.find(mapping => mapping.selected.organization == module.organization &&
          mapping.selected.module == module.module).foreach { mapping =>
          if (module != mapping.selected)
            sys.error("[sbt-cozy artifact] conflicting attributed module on " + configuration + " classpath: " + module)
        }
      }
    }
    CozyDevelopmentArtifactOverlay.validateClasspath(input, report, classpath.map(_.data), configuration)
  }

  private def _record_consumer(input: Option[CozyDevelopmentArtifactOverlay.Input], expected: Seq[ModuleID],
    declarations: Option[Seq[CozyDevelopmentArtifactOverlay.ProjectReference]], fullversion: String, binaryversion: String,
    report: UpdateReport, classpath: Seq[Attributed[File]], project: String, configuration: String,
    origins: Vector[CozyDevelopmentArtifactOverlay.ProjectOrigin], ownproducts: Seq[File]): Unit =
    input.filter(_.kind == "consumer").foreach { value =>
      val scoped = _consumer_input(value, expected, declarations, fullversion, binaryversion)
      val evidence = if (declarations.nonEmpty)
        CozyDevelopmentArtifactOverlay.validateProjectOrigins(origins, _entries(classpath), configuration, ownproducts) else Vector.empty
      CozyDevelopmentArtifactOverlay.record(scoped, report, classpath.map(_.data), project, configuration, evidence)
    }
  override def requires: Plugins = plugins.JvmPlugin
  override def trigger: PluginTrigger = noTrigger

  override lazy val projectSettings: Seq[Def.Setting[_]] = Seq(
    cozyDevelopmentModules := Seq.empty,
    cozyDevelopmentProjectReferences := None,
    _scoped_selection := {
      val root = (LocalRootProject / baseDirectory).value
      sys.props.get("sm.artifact.selection").map { path =>
        CozyDevelopmentArtifactOverlay.readSelection(file(path), root)
      }
    },
    _selection := _scoped_selection.value.collect { case CozyDevelopmentArtifactOverlay.JarSelection(input) =>
      java.nio.file.Files.deleteIfExists(input.result)
      input
    },
    _car_selection := _scoped_selection.value.collect { case input: CozyDevelopmentArtifactOverlay.CarSelection => input },
    _publish_scoped_car := sys.error("Scoped CAR publication requires an admitted Cozy CAR producer"),
    resolvers ++= _selection.value.toSeq.map(input =>
      Resolver.file("sm-artifact-" + input.scope, input.repository.toFile)(Resolver.ivyStylePatterns)),
    dependencyOverrides ++= _selection.value.toSeq.flatMap(_.mappings.map(mapping =>
      ModuleID(mapping.selected.organization, mapping.selected.module, mapping.selected.version).withCrossVersion(CrossVersion.disabled))),
    _projectorigins := Def.taskDyn {
      val input = _selection.value
      val declarations = cozyDevelopmentProjectReferences.value
      val project = thisProject.value
      val build = thisProjectRef.value.build
      input.foreach(value => _check_project_references(value, project, build, declarations))
      val selected = input.filter(_.kind == "consumer").toSeq.flatMap(_ => declarations.toSeq.flatten)
      val tasks = selected.map { declaration =>
        val ref = declaration.reference
        Def.task {
          val module = (ref / projectID).value
          val name = CrossVersion(module.crossVersion, (ref / scalaVersion).value, (ref / scalaBinaryVersion).value).
            map(_(module.name)).getOrElse(module.name)
          CozyDevelopmentArtifactOverlay.ProjectOrigin(declaration,
            CozyDevelopmentArtifactOverlay.Coordinate(module.organization, name, module.revision),
            CozyDevelopmentArtifactOverlay.Coordinate(module.organization, module.name, module.revision),
            (ref / Compile / classDirectory).value, (ref / Compile / packageBin).value)
        }
      }
      val empty: Def.Initialize[Task[Vector[CozyDevelopmentArtifactOverlay.ProjectOrigin]]] =
        Def.task { Vector.empty[CozyDevelopmentArtifactOverlay.ProjectOrigin] }
      tasks.foldLeft(empty) { (acc, task) => Def.task { acc.value :+ task.value } }
    }.value,
    _checkcompile := {
      val classpath = (Compile / dependencyClasspath).value
      val ownproducts = Vector((Compile / classDirectory).value)
      val origins = _projectorigins.value
      val declarations = cozyDevelopmentProjectReferences.value
      val input = _selection.value
      val report = update.value
      val unmanaged = (Compile / unmanagedJars).value
      val expected = cozyDevelopmentModules.value
      val overrides = (Compile / dependencyOverrides).value.toSeq
      val repositories = (Compile / resolvers).value
      val fullversion = scalaVersion.value
      val binaryversion = scalaBinaryVersion.value
      val project = thisProject.value
      val build = thisProjectRef.value.build
      val isplugin = sbtPlugin.value
      input.foreach { value =>
        if (isplugin) sys.error("[sbt-cozy artifact] sbt-plugin projects are unsupported")
        if (unmanaged.nonEmpty) sys.error("[sbt-cozy artifact] unmanaged JARs are unsupported with explicit selection")
        _check_project_references(value, project, build, declarations)
        val scoped = _consumer_input(value, expected, declarations, fullversion, binaryversion)
        CozyDevelopmentArtifactOverlay.validateSettings(scoped, expected, overrides, repositories, fullversion, binaryversion)
        _check_classpath(scoped, report, classpath, "Compile", value.kind == "consumer" && declarations.nonEmpty)
        if (value.kind == "consumer" && declarations.nonEmpty) {
          CozyDevelopmentArtifactOverlay.validateConsumerParticipation(value, scoped, report)
          CozyDevelopmentArtifactOverlay.validateConsumerOrigins(scoped, report, _entries(classpath), "Compile")
          CozyDevelopmentArtifactOverlay.validateProjectOrigins(origins, _entries(classpath), "Compile", ownproducts)
        }
      }
      ()
    },
    _checktest := {
      val classpath = (Test / dependencyClasspath).value
      val ownproducts = Vector((Compile / classDirectory).value)
      val origins = _projectorigins.value
      val declarations = cozyDevelopmentProjectReferences.value
      val input = _selection.value
      val report = update.value
      val unmanaged = (Test / unmanagedJars).value
      val expected = cozyDevelopmentModules.value
      val overrides = (Test / dependencyOverrides).value.toSeq
      val repositories = (Test / resolvers).value
      val fullversion = scalaVersion.value
      val binaryversion = scalaBinaryVersion.value
      val project = thisProject.value
      val build = thisProjectRef.value.build
      val isplugin = sbtPlugin.value
      input.foreach { value =>
        if (isplugin) sys.error("[sbt-cozy artifact] sbt-plugin projects are unsupported")
        if (unmanaged.nonEmpty) sys.error("[sbt-cozy artifact] unmanaged JARs are unsupported with explicit selection")
        _check_project_references(value, project, build, declarations)
        val scoped = _consumer_input(value, expected, declarations, fullversion, binaryversion)
        CozyDevelopmentArtifactOverlay.validateSettings(scoped, expected, overrides, repositories, fullversion, binaryversion)
        _check_classpath(scoped, report, classpath, "Test", value.kind == "consumer" && declarations.nonEmpty)
        if (value.kind == "consumer" && declarations.nonEmpty) {
          CozyDevelopmentArtifactOverlay.validateConsumerParticipation(value, scoped, report)
          CozyDevelopmentArtifactOverlay.validateConsumerOrigins(scoped, report, _entries(classpath), "Test")
          CozyDevelopmentArtifactOverlay.validateProjectOrigins(origins, _entries(classpath), "Test", ownproducts)
        }
      }
      ()
    },
    Compile / compile := {
      val compiled = ((Compile / compile) dependsOn _checkcompile).value
      _record_consumer(_selection.value, cozyDevelopmentModules.value, cozyDevelopmentProjectReferences.value,
        scalaVersion.value, scalaBinaryVersion.value, update.value, (Compile / dependencyClasspath).value,
        thisProject.value.id, "Compile", _projectorigins.value, Vector((Compile / classDirectory).value))
      compiled
    },
    Runtime / dependencyClasspath := Def.taskDyn {
      val classpath = (Runtime / dependencyClasspath).value
      val input = _selection.value
      val declarations = cozyDevelopmentProjectReferences.value
      if (input.exists(_.kind == "consumer") && declarations.nonEmpty) Def.task {
        val report = update.value
        val expected = cozyDevelopmentModules.value
        val fullversion = scalaVersion.value
        val binaryversion = scalaBinaryVersion.value
        val overrides = (Runtime / dependencyOverrides).value.toSeq
        val repositories = (Runtime / resolvers).value
        val unmanaged = (Runtime / unmanagedJars).value
        val project = thisProject.value
        val build = thisProjectRef.value.build
        val isplugin = sbtPlugin.value
        val origins = _projectorigins.value
        val ownproducts = Vector((Compile / classDirectory).value)
        input.foreach { value =>
          if (isplugin) sys.error("[sbt-cozy artifact] sbt-plugin projects are unsupported")
          if (unmanaged.nonEmpty) sys.error("[sbt-cozy artifact] unmanaged JARs are unsupported with explicit selection")
          _check_project_references(value, project, build, declarations)
          val scoped = _consumer_input(value, expected, declarations, fullversion, binaryversion)
          CozyDevelopmentArtifactOverlay.validateSettings(scoped, expected, overrides, repositories, fullversion, binaryversion)
          CozyDevelopmentArtifactOverlay.validateConsumerParticipation(value, scoped, report)
          _check_classpath(scoped, report, classpath, "Runtime", true)
          CozyDevelopmentArtifactOverlay.validateConsumerOrigins(scoped, report, _entries(classpath), "Runtime")
          val evidence = CozyDevelopmentArtifactOverlay.validateProjectOrigins(origins, _entries(classpath), "Runtime", ownproducts)
          CozyDevelopmentArtifactOverlay.record(scoped, report, classpath.map(_.data), project.id, "Runtime", evidence)
        }
        classpath
      } else Def.task { classpath }
    }.value,
    Test / compile := ((Test / compile) dependsOn _checktest).value,
    Test / test := {
      ((Test / test) dependsOn _checktest).value
      _record_consumer(_selection.value, cozyDevelopmentModules.value, cozyDevelopmentProjectReferences.value,
        scalaVersion.value, scalaBinaryVersion.value, update.value, (Test / dependencyClasspath).value,
        thisProject.value.id, "Test", _projectorigins.value, Vector((Compile / classDirectory).value))
    },
    Test / testOnly := {
      (Test / testOnly).evaluated
      _record_consumer(_selection.value, cozyDevelopmentModules.value, cozyDevelopmentProjectReferences.value,
        scalaVersion.value, scalaBinaryVersion.value, update.value, (Test / dependencyClasspath).value,
        thisProject.value.id, "Test", _projectorigins.value, Vector((Compile / classDirectory).value))
    },
    Test / testQuick := {
      (Test / testQuick).evaluated
      _record_consumer(_selection.value, cozyDevelopmentModules.value, cozyDevelopmentProjectReferences.value,
        scalaVersion.value, scalaBinaryVersion.value, update.value, (Test / dependencyClasspath).value,
        thisProject.value.id, "Test", _projectorigins.value, Vector((Compile / classDirectory).value))
    },
    smDevelopmentArtifactPublish := Def.taskDyn {
      if (_car_selection.value.nonEmpty) Def.task { _publish_scoped_car.value }
      else _publish_jar
    }.value
  )

  private def _publish_jar: Def.Initialize[Task[File]] = Def.taskDyn {
    val input = _selection.value.getOrElse(sys.error("smDevelopmentArtifactPublish requires sm.artifact.selection"))
    val build = thisProjectRef.value.build
    if (input.producers.nonEmpty) {
      val tasks = input.producers.map { declared =>
        val ref = ProjectRef(build, declared.project)
        Def.task {
          val project = (ref / projectID).value
          val structure = (ref / thisProject).value
          val fullversion = (ref / scalaVersion).value
          val binaryversion = (ref / scalaBinaryVersion).value
          val crossname = CrossVersion(project.crossVersion, fullversion, binaryversion)
          val modulename = crossname.fold(project.name)(_(project.name))
          _check_project_references(input, structure, build)
          CozyDevelopmentArtifactOverlay.BatchMember(declared.producer, (ref / Compile / packageBin).value,
            (ref / makeIvyXml).value, project.organization, modulename, project.revision, (ref / update).value,
            (ref / packagedArtifacts).value.toVector, crossname)
        }
      }
      val empty: Def.Initialize[Task[Vector[CozyDevelopmentArtifactOverlay.BatchMember]]] =
        Def.task { Vector.empty[CozyDevelopmentArtifactOverlay.BatchMember] }
      val joined = tasks.foldLeft(empty) { (acc, task) =>
        Def.task { acc.value :+ task.value }
      }
      Def.task {
        val members = joined.value
        CozyDevelopmentArtifactOverlay.publishBatch(input, members).head
      }
    } else Def.task {
      val project = projectID.value
      val modulename = CrossVersion(project.crossVersion, scalaVersion.value, scalaBinaryVersion.value).
        map(_(project.name)).getOrElse(project.name)
      CozyDevelopmentArtifactOverlay.publish(input, (Compile / packageBin).value, makeIvyXml.value,
        project.organization, modulename, project.revision, update.value)
    }
  }
}
