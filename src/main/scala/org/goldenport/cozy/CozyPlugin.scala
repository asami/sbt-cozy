package org.goldenport.cozy

import java.time.Instant
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, LinkOption}
import java.util.zip.ZipFile
import scala.collection.JavaConverters._

import sbt._
import sbt.Keys._
import scala.sys.process._

/*
 * @since   Mar. 22, 2026
 *  version Mar. 23, 2026
 *  version Mar. 25, 2026
 *  version Apr.  1, 2026
 *  version Apr.  4, 2026
 *  version Apr. 25, 2026
 *  version May. 26, 2026
 *  version Jun. 18, 2026
 *  version Aug.  8, 2026
 *  version Sep. 28, 2026
 *  version Oct. 31, 2026
 *  version Nov. 27, 2026
 * @version Dec.  2, 2026
 * @author  ASAMI, Tomoharu
 */
final case class CozyProjectConfig(
  values: Map[String, String],
  lists: Map[String, Seq[String]]
) {
  def merge(overrideConfig: CozyProjectConfig): CozyProjectConfig = {
    val authored = overrideConfig.values.keySet ++ overrideConfig.lists.keySet
    // Some parsed maps retain an authored empty marker alongside their children.
    // Only leaves replace a subtree; a map marker must preserve shared siblings.
    val replaced = authored.filterNot(key => authored.exists(_.startsWith(key + ".")))
    def _retained_(key: String): Boolean =
      !replaced.exists(path => key == path || key.startsWith(path + ".") || path.startsWith(key + "."))
    CozyProjectConfig(
      values.filter { case (key, _) => _retained_(key) } ++ overrideConfig.values,
      lists.filter { case (key, _) => _retained_(key) } ++ overrideConfig.lists
    )
  }

  def value(path: String): Option[String] = values.get(path).map(_.trim).filter(_.nonEmpty)
  def isAuthored(path: String): Boolean = values.contains(path) || lists.contains(path)
  def boolean(path: String): Option[Boolean] = value(path).map(_.toLowerCase(java.util.Locale.ROOT)).collect {
    case "true" | "yes" | "on" => true
    case "false" | "no" | "off" => false
  }
  def list(path: String): Seq[String] = lists.getOrElse(path, Seq.empty).map(_.trim).filter(_.nonEmpty)
  def mapUnder(path: String): Map[String, String] = {
    val prefix = path + "."
    values.collect {
      case (k, v) if k.startsWith(prefix) && v.trim.nonEmpty => k.substring(prefix.length) -> v.trim
    }
  }
}
object CozyProjectConfig {
  val empty: CozyProjectConfig = CozyProjectConfig(Map.empty, Map.empty)

  def load(file: File): CozyProjectConfig =
    if (file.isFile)
      parse(Files.readAllLines(file.toPath, StandardCharsets.UTF_8).asScala.toSeq)
    else
      empty

  def loadLayers(files: Seq[File]): CozyProjectConfig =
    files.foldLeft(empty)((config, file) => config.merge(load(file)))

  def parse(lines: Seq[String]): CozyProjectConfig = {
    var stack = Vector.empty[(Int, String)]
    var values = Map.empty[String, String]
    var lists = Map.empty[String, Vector[String]]

    def _current_path_ = stack.map(_._2).mkString(".")

    lines.foreach { raw =>
      val line = if (raw.trim.startsWith("#")) "" else raw
      if (line.trim.nonEmpty) {
        val indent = line.takeWhile(_ == ' ').length
        val trimmed = line.trim
        if (trimmed.startsWith("- ")) {
          stack = stack.dropRight(stack.reverse.takeWhile(_._1 >= indent).length)
          val key = _current_path_
          if (key.nonEmpty)
            lists = lists.updated(key, lists.getOrElse(key, Vector.empty) :+ _unquote(trimmed.substring(2).trim))
        } else {
          val n = trimmed.indexOf(':')
          if (n >= 0) {
            val key = trimmed.substring(0, n).trim
            val rest = trimmed.substring(n + 1).trim
            stack = stack.dropRight(stack.reverse.takeWhile(_._1 >= indent).length)
            val path = (stack.map(_._2) :+ key).mkString(".")
            if (rest.isEmpty && _canonical_identity_path(path)) {
              values = values.updated(path, "")
            } else if (rest.isEmpty) {
              stack = stack :+ (indent -> key)
            } else if (rest == "[]")
              lists = lists.updated(path, Vector.empty)
            else
              values = values.updated(path, _scalar(path, rest))
          }
        }
      }
    }
    CozyProjectConfig(values, lists)
  }

  private def _scalar(path: String, s: String): String = {
    val t = s.trim
    if (_canonical_identity_path(path) && (t == "null" || t == "~")) "" else _unquote(t)
  }

  private def _canonical_identity_path(path: String): Boolean =
    path == "project.namespace" ||
      path == "project.id" ||
      path == "project.component.version"

  private def _unquote(s: String): String = {
    val t = s.trim
    if (t.length >= 2 && ((t.head == '"' && t.last == '"') || (t.head == '\'' && t.last == '\'')))
      t.substring(1, t.length - 1)
    else
      t
  }
}

private[cozy] object CozyGenerationVersionContract {
  val CNCF_VERSION_KEY = "generation.versions.cncf"
  val COZY_VERSION_KEY = "generation.versions.cozy"
  val TARGET_KEY = "generation.target"

  def generationTarget(projectMetadata: CozyProjectConfig): String = {
    val packaging = CozyPackagingPolicy.resolve(projectMetadata).packaging
    val kind = projectMetadata.value("project.kind").map(_.trim.toLowerCase(java.util.Locale.ROOT))
    if (kind.contains("library") && packaging == "maven") "library" else "cncf"
  }

  def requireGenerationTarget(projectMetadata: CozyProjectConfig, target: String): String = {
    val normalized = target.trim.toLowerCase(java.util.Locale.ROOT)
    normalized match {
      case "library" =>
        if (_requires_exact_versions(projectMetadata))
          sys.error("[sbt-cozy] CAR/SAR projects cannot use cozyGenerationTarget := \"library\".")
        normalized
      case "cncf" => normalized
      case other => sys.error(s"[sbt-cozy] unsupported cozyGenerationTarget '$other'. Expected 'cncf' or 'library'.")
    }
  }

  def projectVersions(projectMetadata: CozyProjectConfig): Map[String, String] =
    projectVersions(projectMetadata, generationTarget(projectMetadata))

  def projectVersions(projectMetadata: CozyProjectConfig, generationTarget: String): Map[String, String] = {
    val target = requireGenerationTarget(projectMetadata, generationTarget)
    val cozyversion = projectMetadata.value("build.cozyVersion")
    val cncfdependencies = projectMetadata.
      list("build.dependencies.compile").
      flatMap(coordinate => _cncf_version(coordinate).map(coordinate -> _))
    val cncfversions = cncfdependencies.map(_._2)
    val exactversionsrequired = _requires_exact_versions(projectMetadata)
    if (target == "library" && cncfdependencies.nonEmpty)
      sys.error(
        s"""[sbt-cozy] library generation rejects project.yaml CNCF compile dependencies: ${cncfdependencies.map(_._1).sorted.mkString(", ")}. Use cozyGenerationTarget := "cncf"."""
      )
    if (exactversionsrequired && cncfversions.isEmpty)
      sys.error(
        "[sbt-cozy] CAR/SAR generation requires exactly one project.yaml CNCF compile dependency."
      )
    if (cncfdependencies.size > 1)
      sys.error(
        s"[sbt-cozy] project.yaml declares multiple CNCF compile dependencies: ${cncfdependencies.map(_._1).sorted.mkString(", ")}"
      )
    cozyversion.map(COZY_VERSION_KEY -> _).toMap ++
      cncfversions.headOption.map(CNCF_VERSION_KEY -> _).toMap
  }

  def merge(
    projectMetadata: CozyProjectConfig,
    overrides: Map[String, String]
  ): Map[String, String] =
    merge(projectMetadata, overrides, generationTarget(projectMetadata))

  def merge(
    projectMetadata: CozyProjectConfig,
    overrides: Map[String, String],
    generationTarget: String
  ): Map[String, String] = {
    val target = requireGenerationTarget(projectMetadata, generationTarget)
    val projectversions = projectVersions(projectMetadata, target)
    overrides.get(TARGET_KEY).map(_.trim).filter(_.nonEmpty).filter(_ != target).foreach { actual =>
      sys.error(
        s"[sbt-cozy] exact generation target sources disagree: project=$target owning-build-bridge=$actual"
      )
    }
    val conflicts = projectversions.toVector.flatMap {
      case (key, expected) =>
        overrides.get(key).
          map(_.trim).
          filter(value => value.nonEmpty && value != expected).
          map(actual => s"$key project=$expected owning-build-bridge=$actual")
    }
    if (conflicts.nonEmpty)
      sys.error(
        s"[sbt-cozy] exact generation version sources disagree: ${conflicts.sorted.mkString(", ")}"
      )
    val merged = overrides ++ projectversions + (TARGET_KEY -> target)
    if (target == "library") {
      if (!merged.get(COZY_VERSION_KEY).exists(_.trim.nonEmpty))
        sys.error("[sbt-cozy] library generation requires a nonempty generation.versions.cozy pin.")
      Vector(
        CNCF_VERSION_KEY,
        "runtime.cncf.descriptor"
      ).find(merged.contains).foreach { key =>
        sys.error(s"""[sbt-cozy] library generation rejects supplied $key. Use cozyGenerationTarget := "cncf".""")
      }
    }
    merged
  }

  def delegateVersion(
    projectMetadata: CozyProjectConfig,
    configuredVersion: Option[String]
  ): Option[String] = {
    val projectversion = projectMetadata.value("build.cozyVersion")
    val configured = configuredVersion.map(_.trim).filter(_.nonEmpty)
    (projectversion, configured) match {
      case (Some(expected), Some(actual)) if expected != actual =>
        sys.error(
          s"[sbt-cozy] Cozy delegate version disagrees with project.yaml: project=$expected delegate=$actual"
        )
      case (Some(expected), _) =>
        Some(expected)
      case (None, value) =>
        value
    }
  }

  def delegateCommand(
    projectMetadata: CozyProjectConfig,
    configuredVersion: Option[String],
    configuredCommand: Seq[String],
    legacyRoute: Option[String] = sys.env.get("SBT_COZY_LEGACY_DELEGATE_ROUTE"),
    generationTarget: Option[String] = None
  ): Seq[String] = {
    val command = configuredCommand.map(_.trim).filter(_.nonEmpty)
    val version = delegateVersion(projectMetadata, configuredVersion)
    val route = CozySbtBridge.legacyRoute(legacyRoute)
    val target = requireGenerationTarget(
      projectMetadata,
      generationTarget.getOrElse(CozyGenerationVersionContract.generationTarget(projectMetadata))
    )
    if (_requires_exact_versions(projectMetadata)) {
      val cncfversion = projectVersions(projectMetadata, target)(CNCF_VERSION_KEY)
      if (route == "sbt")
        sys.error("[sbt-cozy] legacy sbt route is not permitted for CAR/SAR projects.")
      if (command.nonEmpty)
        sys.error(
          "[sbt-cozy] CAR/SAR delegated generation does not permit Cozy configuration generation.delegate.command."
        )
      version match {
        case Some(exactversion) =>
          if (route == "cs") CozySbtBridge.legacyCoursierCommand(exactversion)
          else CozySbtBridge.launcherCommand(exactversion)
        case None =>
          if (route == "cs")
            sys.error("[sbt-cozy] legacy cs route requires an exact Cozy version.")
          CozySbtBridge.launcherCommandForCncf(cncfversion)
      }
    } else {
      if (route == "cs") {
        if (command.nonEmpty)
          sys.error("[sbt-cozy] legacy cs route conflicts with a custom delegate command.")
        CozySbtBridge.legacyCoursierCommand(version.getOrElse(
          sys.error("[sbt-cozy] legacy cs route requires an exact Cozy delegate version.")
        ))
      } else
        command.headOption.map(_ => command).getOrElse(
          version.map(CozySbtBridge.launcherCommand).
            orElse(projectVersions(projectMetadata, target).get(CNCF_VERSION_KEY).map(CozySbtBridge.launcherCommandForCncf)).
            getOrElse(Seq("cozy"))
        )
    }
  }

  def delegateProjectDir(
    projectMetadata: CozyProjectConfig,
    configuredProjectDir: Option[File],
    environmentProjectDir: Option[File]
  ): Option[File] = {
    if (_requires_exact_versions(projectMetadata)) {
      if (environmentProjectDir.nonEmpty)
        sys.error(
          "[sbt-cozy] CAR/SAR delegated generation does not permit ambient SBT_COZY_PROJECT_DIR."
        )
    }
    configuredProjectDir.orElse(environmentProjectDir)
  }

  private def _requires_exact_versions(
    projectmetadata: CozyProjectConfig
  ): Boolean = {
    val packaging = CozyPackagingPolicy.resolve(projectmetadata).packaging
    packaging == "car" || packaging == "sar"
  }

  private def _cncf_version(coordinate: String): Option[String] = {
    val parts = coordinate.split(':').toVector.map(_.trim).filter(_.nonEmpty)
    parts match {
      case Vector("org.goldenport", artifact, version)
          if artifact == "goldenport-cncf" || artifact.startsWith("goldenport-cncf_") =>
        Option(version).filter(_.nonEmpty)
      case _ =>
        None
    }
  }
}

private[cozy] final case class CozyPackagingPolicy(
  packaging: String,
  wireStandardPublishTasks: Boolean
)
private[cozy] object CozyPackagingPolicy {
  def resolve(projectmetadata: CozyProjectConfig): CozyPackagingPolicy = {
    val explicitpackaging = projectmetadata.value("packaging.kind")
    val projectarchive = projectmetadata
      .value("project.kind")
      .map(_.toLowerCase(java.util.Locale.ROOT))
      .filter(x => x == "car" || x == "sar")
    val packaging = explicitpackaging
      .orElse(projectarchive)
      .map(_.toLowerCase(java.util.Locale.ROOT))
      .getOrElse("maven")
    val wirestandardpublishtasks = packaging == "car" || packaging == "sar"
    CozyPackagingPolicy(packaging, wirestandardpublishtasks)
  }
}

final case class CozyCoursierChannelEntry(
  name: String,
  repositories: Seq[String],
  dependencies: Seq[String],
  mainClass: String
)

private[cozy] object ComponentApiDependencyResolution {
  def isRequired(dependencies: Seq[CarDependency]): Boolean = dependencies.nonEmpty
}

private[cozy] final case class CarPublicationProjection(
  release: CarComponentReleaseProjection,
  archive: File,
  destination: File
)

private[cozy] object CarPublicationCoordinate {
  def _project(
    projectmetadata: CozyProjectConfig,
    scalabinaryversion: String,
    target: File,
    warehouse: File
  ): CarPublicationProjection = {
    val release = _component_release(projectmetadata, scalabinaryversion)
    CarPublicationProjection(
      release,
      target / release._car_filename,
      warehouse / "repository" / "car" / release._car_repository_relative_path
    )
  }

  def _component_release(
    projectmetadata: CozyProjectConfig,
    scalabinaryversion: String
  ): CarComponentReleaseProjection = {
    val admitted = CozyProjectIdentityContract.requireAdmitted(projectmetadata, scalabinaryversion)
    val namespace = admitted.canonicalNamespace.getOrElse(
      sys.error("[sbt-cozy] component.identity.namespace.required")
    )
    val localid = admitted.canonicalLocalId.getOrElse(
      sys.error("[sbt-cozy] component.identity.local-id.required")
    )
    CarComponentIdentityAdapter.projectRelease(
      namespace,
      localid,
      scalabinaryversion,
      admitted.effectiveVersion
    ).fold(error => sys.error(s"[sbt-cozy] ${error.code()}"), identity)
  }

  def _generation_settings(
    projectmetadata: CozyProjectConfig,
    scalabinaryversion: String
  ): Map[String, String] = {
    val release = _component_release(projectmetadata, scalabinaryversion)
    Map(
      "component.namespace" -> release.identity.mavenGroupId(),
      "component.id" -> release.identity.componentId().localId().value(),
      "component.version" -> release._release
    ) ++ projectmetadata.value("project.component.displayName").map(
      "component.display-name" -> _
    )
  }
}

private[cozy] object CozyCncfRuntimeDescriptor {
  private val _entry_path = "META-INF/cncf/runtime.yaml"

  def extractRequired(classpath: Seq[File], target: File): File =
    extract(classpath, target).getOrElse {
      sys.error(s"[sbt-cozy] CNCF runtime descriptor is unavailable in resolved dependencies: ${_entry_path}")
    }

  def extractRequired(classpath: Seq[File], target: File, sourceDescriptor: Option[File]): File =
    sourceDescriptor match {
      case None => extractRequired(classpath, target)
      case Some(source) =>
        if (!Files.isRegularFile(source.toPath, LinkOption.NOFOLLOW_LINKS))
          sys.error(
            s"[sbt-cozy] explicit CNCF runtime descriptor input is not a regular file (symbolic links are not allowed): ${source.getAbsolutePath}"
          )
        val bytes = Files.readAllBytes(source.toPath)
        IO.createDirectory(target.getParentFile)
        IO.write(target, bytes)
        target
    }

  def extract(classpath: Seq[File], target: File): Option[File] = {
    val candidates = classpath.map(_.getAbsoluteFile.toPath.normalize().toFile).distinct.flatMap { owner =>
      if (owner.isDirectory) {
        val resource = new File(owner, _entry_path)
        if (resource.isFile)
          Some(owner -> java.nio.file.Files.readAllBytes(resource.toPath))
        else
          None
      } else if (owner.isFile && owner.getName.endsWith(".jar")) {
        val zip = new ZipFile(owner)
        try {
          Option(zip.getEntry(_entry_path)).map { entry =>
            val stream = zip.getInputStream(entry)
            try owner -> stream.readAllBytes()
            finally stream.close()
          }
        } finally {
          zip.close()
        }
      } else {
        None
      }
    }
    candidates match {
      case Seq() => None
      case Seq((_, bytes)) =>
        IO.createDirectory(target.getParentFile)
        IO.write(target, bytes)
        Some(target)
      case xs =>
        sys.error(s"[sbt-cozy] multiple CNCF runtime descriptors resolved: ${xs.map(_._1.getAbsolutePath).mkString(", ")}")
    }
  }
}

private[cozy] object CozyScaladocArchive {
  private val _schema = "cozy.component-scaladoc.v1"
  private val _manifest_file_name = "scaladoc-manifest.json"
  private val _source_link = "(?is)<a\\b[^>]*\\bhref\\s*=\\s*[\"'][^\"']+[\"'][^>]*>\\s*source\\s*</a>".r
  final case class Entry(path: String)

  def requirePublicOptions(options: Seq[String]): Unit = {
    val prohibited = options.filter { option =>
      val lower = option.trim.toLowerCase(java.util.Locale.ROOT)
      lower == "-private" ||
        lower.startsWith("-doc-source-url") ||
        lower.startsWith("-source-links")
    }
    if (prohibited.nonEmpty)
      sys.error(s"[sbt-cozy] cozyScaladocArchive requires public Scaladoc without source links; prohibited scalacOptions: ${prohibited.mkString(", ")}")
  }

  def stage(documentation: File, directory: File): File = {
    val root = documentation.toPath.toAbsolutePath.normalize()
    val staged = directory.toPath.toAbsolutePath.normalize()
    _require_directory(root, "Compile / doc Scaladoc directory")
    val entries = _actual_entries(root)
    _require_entries(entries, root)
    if (!entries.exists(_.path == "index.html"))
      sys.error(s"[sbt-cozy] Scaladoc generation is missing index.html: $root")
    if (!entries.exists(entry => _is_search_or_symbol_evidence(entry.path)))
      sys.error(s"[sbt-cozy] Scaladoc generation is missing generated search or symbol evidence: $root")
    _require_no_source_disclosure(root, entries)
    entries.foreach { entry =>
      val destination = _selected_output(staged, entry.path)
      Option(destination.getParent).foreach(Files.createDirectories(_))
      Files.copy(root.resolve(entry.path), destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
    val manifest = _selected_output(staged, _manifest_file_name)
    Files.write(manifest, _render(entries).getBytes(StandardCharsets.UTF_8))
    directory
  }

  private def _selected_output(root: java.nio.file.Path, relative: String): java.nio.file.Path = {
    val selected = relative.split('/').foldLeft(root) { (parent, segment) =>
      if (Files.isSymbolicLink(parent) ||
          (Files.exists(parent, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(parent)))
        sys.error(s"[sbt-cozy] Scaladoc staging parent is unsafe or not a directory: $parent")
      parent.resolve(segment)
    }
    if (Files.isSymbolicLink(selected) ||
        (Files.exists(selected, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(selected)))
      sys.error(s"[sbt-cozy] Scaladoc staging output is unsafe or not a regular file: $selected")
    selected
  }

  private def _require_entries(entries: Vector[Entry], directory: java.nio.file.Path): Unit = {
    if (entries.isEmpty || entries.map(_.path) != entries.map(_.path).sorted || entries.map(_.path).distinct.size != entries.size)
      sys.error(s"[sbt-cozy] Scaladoc manifest entries are not uniquely sorted: $directory")
    entries.foreach { entry =>
      if (!_is_safe_relative_path(entry.path) || entry.path == _manifest_file_name)
        sys.error(s"[sbt-cozy] Scaladoc manifest contains an unsafe staged entry: ${entry.path}")
    }
  }

  private def _actual_entries(directory: java.nio.file.Path): Vector[Entry] = {
    val stream = Files.walk(directory)
    try {
      stream.iterator().asScala.toVector.collect {
        case path if path != directory && Files.isSymbolicLink(path) =>
          sys.error(s"[sbt-cozy] Scaladoc staging must not contain a symbolic link: $path")
        case path if Files.isRegularFile(path) =>
          val relative = directory.relativize(path).toString.replace('\\', '/')
          if (!_is_safe_relative_path(relative))
            sys.error(s"[sbt-cozy] Scaladoc staging contains an unsafe path: $relative")
          if (relative == _manifest_file_name || _is_source_page(relative)) None else Some(Entry(relative))
      }.flatten.sortBy(_.path)
    } finally {
      stream.close()
    }
  }

  private def _require_no_source_disclosure(directory: java.nio.file.Path, entries: Vector[Entry]): Unit =
    entries.foreach { entry =>
      val lower = entry.path.toLowerCase(java.util.Locale.ROOT)
      if (_is_source_page(lower))
        sys.error(s"[sbt-cozy] Scaladoc source-page material is forbidden: ${entry.path}")
      if (_is_text_path(lower)) {
        val text = new String(Files.readAllBytes(directory.resolve(entry.path)), StandardCharsets.UTF_8)
        if (text.toLowerCase(java.util.Locale.ROOT).contains("src-html") || _source_link.findFirstIn(text).nonEmpty)
          sys.error(s"[sbt-cozy] Scaladoc source link or source-page material is forbidden: ${entry.path}")
      }
    }

  // The v1 manifest declares the staged public Scaladoc paths.
  private def _render(selected: Vector[Entry]): String = {
    val entries = selected.map(_render_entry).mkString("[", ",", "]")
    s"""{"schema":"${_schema}","entries":$entries}"""
  }

  private def _render_entry(entry: Entry): String = {
    val path = entry.path.flatMap {
      case '"' => "\\\""
      case '\\' => "\\\\"
      case c if c < ' ' => "\\u" + "%04x".format(c.toInt)
      case c => c.toString
    }
    s"""{"path":"$path"}"""
  }

  private def _require_directory(path: java.nio.file.Path, label: String): Unit =
    if (Files.isSymbolicLink(path) || !Files.isDirectory(path))
      sys.error(s"[sbt-cozy] $label is missing, unsafe, or not a directory: $path")

  private def _is_safe_relative_path(path: String): Boolean =
    path.nonEmpty &&
      !path.startsWith("/") &&
      !path.endsWith("/") &&
      !path.contains('\\') &&
      path.split('/').forall(segment => segment.nonEmpty && segment != "." && segment != "..")

  private def _is_source_page(path: String): Boolean =
    path == "src-html" || path.startsWith("src-html/")

  private def _is_search_or_symbol_evidence(path: String): Boolean = {
    val lower = path.toLowerCase(java.util.Locale.ROOT)
    (lower.contains("search") || lower.contains("index")) &&
      (lower.endsWith(".js") || lower.endsWith(".json"))
  }

  private def _is_text_path(path: String): Boolean =
    Vector(".css", ".html", ".js", ".json").exists(path.endsWith)

}

private[cozy] final case class CozyReleaseSourcePolicy(mode: String, license: String)
private[cozy] final case class CozyReleaseSourceVerification(
  managedmainsources: Seq[File],
  managedmainroots: Seq[File],
  managedtestsources: Seq[File],
  managedtestroots: Seq[File],
  compilescalacoptions: Seq[String],
  testscalacoptions: Seq[String],
  dependencies: Seq[String],
  generators: Seq[String]
)
private[cozy] object CozyReleaseSourcePolicy {
  private val _prefix = "packaging.car.release_source"

  def resolve(metadata: CozyProjectConfig): Option[CozyReleaseSourcePolicy] = {
    val authored = (metadata.values.keySet ++ metadata.lists.keySet).filter { key =>
      key == _prefix || key.startsWith(_prefix + ".")
    }
    if (authored.isEmpty) None
    else {
      val fields = authored.collect {
        case key if key.startsWith(_prefix + ".") => key.substring(_prefix.length + 1)
      }
      val unsupported = fields.filterNot(field => field == "mode" || field == "license")
      if (unsupported.nonEmpty)
        sys.error(s"[sbt-cozy] unsupported packaging.car.release_source fields: ${unsupported.toVector.sorted.mkString(", ")}")
      val mode = metadata.value(_prefix + ".mode").getOrElse("")
      val license = metadata.value(_prefix + ".license").getOrElse("")
      if (mode != "public" && mode != "restricted")
        sys.error("[sbt-cozy] packaging.car.release_source.mode must be exactly public or restricted")
      if (license.isEmpty || license.exists(ch => ch == '\n' || ch == '\r' || ch == '\u0000') || license.contains('\\') || license.contains('/'))
        sys.error("[sbt-cozy] packaging.car.release_source.license must be nonempty and safe")
      Some(CozyReleaseSourcePolicy(mode, license))
    }
  }
}

object CozyPlugin extends AutoPlugin {
  object autoImport {
    type CarDependency = org.goldenport.cozy.CarDependency
    val CarDependency = org.goldenport.cozy.CarDependency
    type CozyCoursierChannelEntry = org.goldenport.cozy.CozyCoursierChannelEntry
    val CozyCoursierChannelEntry = org.goldenport.cozy.CozyCoursierChannelEntry

    val cozySharedConfigFile = settingKey[File]("Shared Cozy config file, normally conf/cozy/config.yaml")
    val cozyConfigFile = settingKey[File]("Project-local Cozy config file, normally .cozy/config.yaml")
    val cozyConfigSources = settingKey[Seq[File]]("Existing Cozy config files in shared-to-local precedence order")
    val cozyProjectConfig = settingKey[CozyProjectConfig]("Merged shared and project-local Cozy config")
    val cozyProjectFile = settingKey[File]("Project publication metadata file, normally project.yaml")
    val cozyProjectMetadata = settingKey[CozyProjectConfig]("Parsed project publication metadata")
    val cozyConfig = settingKey[CozyConfig]("Configuration for sbt-cozy code generation")
    val cozySourceDir = settingKey[File]("Directory containing CML/cozy sources")
    val cozyTargetDir = settingKey[File]("Directory where Scala sources are generated")
    val cozyGeneratorBackend = settingKey[String]("Generator backend. Either 'cozy' or 'legacy'.")
    val cozyDelegateProjectDir = settingKey[Option[File]]("Optional path to cozy project used by delegated generation during development.")
    val cozyDelegateCoursierVersion = settingKey[Option[String]]("Optional exact Cozy version for delegated generation; retained under its legacy setting name.")
    val cozyDelegateCommand = settingKey[Seq[String]]("Command prefix used to execute delegated cozy generation and packaging.")
    val cozyGenerationVersionOverrides = settingKey[Map[String, String]]("Explicit generation version overrides passed to Cozy bridge settings.")
    val cozyGenerationTarget = settingKey[String]("Generation target: 'cncf' for component output or 'library' for pure model output.")
    val cozyCncfRuntimeDescriptorInput = taskKey[Option[File]]("Optional prepared CNCF runtime descriptor source file for cozy backend CNCF generation; otherwise use resolved dependency jars.")
    val cozyCncfRuntimeArtifactInput = taskKey[Option[File]]("Optional native CNCF runtime JAR for explicit Snapshot source-build CAR packaging.")
    val cozySkipUnchangedGeneration = settingKey[Boolean]("Skip code generation when CML timestamps and generator settings are unchanged.")
    val cozyWebDescriptorSync = settingKey[Boolean]("Synchronize src/main/web-inf/form.yaml from CML WEB operation form metadata.")
    val cozyGenerate = taskKey[Seq[File]]("Generate Scala sources from CML/cozy definitions")
    val cozySourceArchive = taskKey[File]("Write the canonical component source archive inventory evidence.")
    val cozyReleaseSourceArchive = taskKey[File]("Stage and strictly verify the opted-in Component release source.")
    val cozyScaladocArchive = taskKey[File]("Generate and stage public Scaladoc for CAR packaging.")
    val cozyProductionScaladoc = settingKey[Boolean]("Opt in to ScalaDoc HTML and doc JAR generation for production (non-SNAPSHOT) builds; false by default. Set cozyDocumentationComposition only on the declared Documentation child.")
    val cozyDocumentationComposition = settingKey[Option[File]]("Existing composition for this version-matched Documentation child; ordinary primary CARs leave this unset.")
    val cozyRuntimeClasspathFile = taskKey[File]("Write runtime classpath file for direct Java execution.")
    val cozyDevelopmentRuntimeManifest = taskKey[File]("Write development runtime admission evidence for a CAR project.")
    val cozyRuntimeEvidenceFiles = taskKey[Seq[File]]("Prepare the complete development runtime evidence set.")
    val cozyPrepareRuntime = taskKey[File]("Compile sample outputs and prepare the complete runtime evidence set.")

    val cozyPackaging = settingKey[String]("Effective packaging target, such as 'maven', 'car', or 'sar'.")
    val cozyWireStandardPublishTasks = settingKey[Boolean]("Route sbt publish/publishLocal to Cozy CAR/SAR publication tasks when the project metadata declares an archive project.")
    val cozyCarName = settingKey[String]("Base file name of the generated CAR archive")
    val cozySarName = settingKey[String]("Base file name of the generated SAR archive")
    val cozyComponentApiJar = taskKey[Option[File]]("Build the generated contract-only component API jar when the component provides an API")
    val cozySpiJars = settingKey[Seq[File]]("Additional SPI jars to include under CAR /spi")
    val cozyCarDependencies = settingKey[Seq[CarDependency]]("Exact CAR dependencies whose published component APIs are required for compilation")
    val cozyCarRepositories = settingKey[Seq[String]]("Ordered local and remote CAR repositories")
    val cozyResolvedCarFiles = taskKey[Seq[File]]("Resolve exact CAR dependency archives without compiling their source projects")
    val cozyResolvedCarRuntimeJars = taskKey[Seq[File]]("Resolve implementation and component-local runtime jars from exact CAR dependencies for in-process tests")
    val cozyResolvedComponentApiJars = taskKey[Seq[File]]("Resolve and extract required component API jars from declared CAR dependencies")
    val cozySarExtensionJars = settingKey[Seq[File]]("Injected extension jars to include under SAR /extension")
    val cozyManifestMetadata = settingKey[Map[String, String]]("Additional metadata fields written to the CAR component descriptor")
    val cozyLocalRepositoryDir = settingKey[File]("Legacy local repository directory; publish tasks use cozyWarehouseDir")
    val cozyDistributionDir = settingKey[File]("Release distribution repository directory for cozyDistributeCar/cozyDistributeSar")
    val cozyDistributionRequireReleaseVersion = settingKey[Boolean]("Reject distribution tasks for SNAPSHOT versions")
    val cozyWarehouseDir = settingKey[File]("Warehouse directory indexed by cozyIndexWarehouse")
    val cozyLocalWarehouseDir = settingKey[File]("Local CNCF warehouse root used by cozyPublishLocalCar/cozyPublishLocalSar")
    val cozyWarehouseMavenCoordinates = settingKey[Seq[String]]("Maven coordinates indexed from the warehouse")
    val cozyWarehouseRepositoryArtifacts = settingKey[Seq[String]]("Repository artifact types indexed from the warehouse, such as car or sar")
    val cozyWarehouseRepositoryModules = settingKey[Seq[String]]("Repository artifact module names indexed from the warehouse")
    val cozyWarehouseDownloadSamples = settingKey[Seq[String]]("Download sample publications indexed from the warehouse")
    val cozyPublicationDir = settingKey[File]("Directory where cozyPublishProject writes BoK publication sources")
    val cozyPublicationKind = settingKey[Option[String]]("Optional publication project kind: car, sar, sample-single, or sample-multi")
    val cozyPublicationName = settingKey[Option[String]]("Optional publication stable name used for URLs and BoK keys")
    val cozyPublicationTitle = settingKey[Option[String]]("Optional publication display title")
    val cozyPublicationPath = settingKey[Option[String]]("Optional publication site path from publication.path or project.path")
    val cozyPublicationSamplesDir = settingKey[Option[File]]("Optional sample collection directory for sample-multi publication and distribution")
    val cozyCoursierChannelWarehouseDir = settingKey[Option[File]]("Optional warehouse root for Coursier channel descriptor publication")
    val cozyCoursierChannelPath = settingKey[String]("Warehouse-relative Coursier channel descriptor path")
    val cozyCoursierChannelEntries = settingKey[Seq[CozyCoursierChannelEntry]]("Coursier channel entries published by this project")

    val cozyBuildCar = taskKey[File]("Build Car archive from compiled outputs")
    val cozyBuildSar = taskKey[File]("Build Sar archive from cozy source definitions")
    val cozyPublishCar = taskKey[File]("Publish Car archive and catalog to the warehouse")
    val cozyPublishSar = taskKey[File]("Publish Sar archive and catalog to the warehouse")
    val cozyPublishLocalCar = taskKey[File]("Publish Car archive and catalog to the local CNCF repository")
    val cozyPublishLocalSar = taskKey[File]("Publish Sar archive and catalog to the local CNCF repository")
    val cozyDistributeCar = taskKey[File]("Copy Car archive to the release distribution repository")
    val cozyDistributeSar = taskKey[File]("Copy Sar archive to the release distribution repository")
    val cozyBuildCAR = taskKey[File]("Compatibility alias for cozyBuildCar")
    val cozyBuildSAR = taskKey[File]("Compatibility alias for cozyBuildSar")
    val cozyPublishCAR = taskKey[File]("Compatibility alias for cozyPublishCar")
    val cozyPublishSAR = taskKey[File]("Compatibility alias for cozyPublishSar")
    val cozyDistributeCAR = taskKey[File]("Compatibility alias for cozyDistributeCar")
    val cozyDistributeSAR = taskKey[File]("Compatibility alias for cozyDistributeSar")
    val cozyDistributeSamples = taskKey[Seq[File]]("Copy versioned sample ZIP archives to the release distribution warehouse")
    val cozyPlanDistributeSamples = taskKey[Seq[File]]("Print planned sample ZIP archive paths without writing to the warehouse")
    val cozyDistribute = taskKey[File]("Copy the configured CAR or SAR archive to the release distribution repository")
    val cozyPublishProject = taskKey[File]("Generate SmartDox site BoK publication sources from this sbt project")
    val cozyIndexWarehouse = taskKey[File]("Generate publish.d artifact and release metadata by indexing the warehouse")
    val cozyPublishCoursierChannel = taskKey[File]("Publish configured Coursier channel entries to the warehouse")
    val cozyReviewEvidenceDir = settingKey[File]("Directory for provider-owned sbt CAR Review evidence documents")
    val cozyReviewCiPolicy = settingKey[SbtReviewCiPolicy]("Resolved deterministic/offline execution policy for CAR Review")
    val cozyReviewSbtEvidence = taskKey[File]("Emit deterministic sbt-cozy Review Provider descriptor, request, and task evidence bundle")
    val cozyReviewCbdEndpoint = settingKey[Option[String]]("Explicit private CBD Review HTTP gateway endpoint")
    val cozyReviewCozyProviderVersion = settingKey[Option[String]]("Explicit Cozy Review provider runtime version recorded in the provider descriptor and bundle")
    val cozyReviewSubmit = taskKey[File]("Collect local Cozy and sbt evidence, then submit it to the configured CBD Review gateway")
    val cozyReviewCanonicalJson = taskKey[File]("Write the CBD-owned canonical Review response JSON artifact")
    val cozyReviewAttestation = taskKey[File]("Write the CBD-owned canonical Review attestation artifact")
    val cozyReviewArtifactManifest = taskKey[File]("Write the CBD Review CI artifact manifest")
    val cozyReviewReportMarkdown = taskKey[File]("Write the CBD-owned Markdown projection of the canonical Review report")
    val cozyReviewReportPdf = taskKey[File]("Write the CBD-owned PDF projection of the canonical Review report")
    val cozyReviewReportHtml = taskKey[File]("Write the deterministic HTML projection of the canonical Review report")
    val cozyReviewReportSarif = taskKey[File]("Write the lossy location-bearing Finding SARIF projection")
    val cozyReviewGate = taskKey[Unit]("Fail unless the CBD-owned canonical Review gate passes")
    val cozyReviewPublish = taskKey[File]("Explicitly require a passing CBD Review before release publication")
    val cozyReviewDistribute = taskKey[File]("Explicitly require a passing CBD Review before release distribution")
  }

  import autoImport._

  private[cozy] val _cncf_runtime_descriptor_selection =
    TaskKey[Option[File]]("cozyCncfRuntimeDescriptorSelection", "Select CNCF runtime descriptor preparation for nonempty cozy component sources.")
  private val _cncf_generation_classpath =
    TaskKey[Seq[File]]("cozyCncfGenerationClasspath", "Resolve the Compile inputs available before CAR API generation.")
  private val _generate_scala_sources =
    TaskKey[Seq[File]]("cozyGenerateScalaSources", "Run the configured Cozy source generator.")
  private val _prepare_development_runtime_manifest =
    TaskKey[File]("cozyPrepareDevelopmentRuntimeManifest", "Prepare current development runtime evidence.")
  private val _production_scaladoc_enabled = SettingKey[Boolean]("cozyProductionScaladocEnabled", "Admit explicit production ScalaDoc generation against the selected publication version.")

  override def requires: Plugins = plugins.JvmPlugin && CozyDevelopmentArtifactsPlugin
  override def trigger: PluginTrigger = noTrigger

  override lazy val projectSettings: Seq[Def.Setting[_]] = Seq(
    cozySharedConfigFile := baseDirectory.value / "conf" / "cozy" / "config.yaml",
    cozyConfigFile := baseDirectory.value / ".cozy" / "config.yaml",
    cozyConfigSources := Seq(cozySharedConfigFile.value, cozyConfigFile.value).filter(_.isFile).distinct,
    cozyProjectConfig := CozyProjectConfig.loadLayers(cozyConfigSources.value),
    cozyProjectFile := baseDirectory.value / "project.yaml",
    cozyProjectMetadata := CozyProjectConfig.load(cozyProjectFile.value),
    cozyConfig := CozyConfig.default,
    cozySourceDir := _config_file(baseDirectory.value, cozyProjectConfig.value.value("generation.source_dir")).getOrElse((Compile / sourceDirectory).value / "cozy"),
    cozyTargetDir := _config_file(baseDirectory.value, cozyProjectConfig.value.value("generation.target_dir")).getOrElse((Compile / sourceManaged).value),
    cozyGeneratorBackend := cozyProjectConfig.value.value("generation.backend").orElse(sys.env.get("SBT_COZY_GENERATOR_BACKEND")).getOrElse("cozy"),
    cozyDelegateProjectDir := CozyGenerationVersionContract.delegateProjectDir(
      cozyProjectMetadata.value,
      _config_file(baseDirectory.value, cozyProjectConfig.value.value("generation.delegate.project_dir")),
      sys.env.get("SBT_COZY_PROJECT_DIR").map(file)
    ),
    cozyDelegateCoursierVersion := CozyGenerationVersionContract.delegateVersion(
      cozyProjectMetadata.value,
      cozyProjectConfig.value.
        value("generation.delegate.coursier_version").
        orElse(sys.env.get("SBT_COZY_COURSIER_VERSION"))
    ),
    cozyDelegateCommand := CozyGenerationVersionContract.delegateCommand(
      cozyProjectMetadata.value,
      cozyDelegateCoursierVersion.value,
      cozyProjectConfig.value.list("generation.delegate.command"),
      generationTarget = Some(cozyGenerationTarget.value)
    ),
    cozyGenerationVersionOverrides := Map.empty,
    cozyGenerationTarget := CozyGenerationVersionContract.generationTarget(cozyProjectMetadata.value),
    cozyCncfRuntimeDescriptorInput := None,
    cozyCncfRuntimeArtifactInput := None,
    _cncf_generation_classpath := Def.taskDyn {
      if (ComponentApiDependencyResolution.isRequired(cozyCarDependencies.value))
        // CAR APIs are added to unmanagedJars after generation.
        Def.task { (Compile / internalDependencyClasspath).value.files ++ (Compile / managedClasspath).value.files }
      else
        Def.task { (Compile / dependencyClasspath).value.files }
    }.value,
    _cncf_runtime_descriptor_selection := Def.taskDyn {
      val sourcedir = cozySourceDir.value
      val backend = cozyGeneratorBackend.value.trim.toLowerCase
      val projectmetadata = cozyProjectMetadata.value
      val generationtarget = CozyGenerationVersionContract.requireGenerationTarget(
        projectmetadata,
        cozyGenerationTarget.value
      )
      val cozyfiles = CozyFileLoader.load(sourcedir)
      if (backend == "cozy" && generationtarget == "cncf" && cozyfiles.nonEmpty)
        Def.task { cozyCncfRuntimeDescriptorInput.value }
      else
        Def.task { Option.empty[File] }
    }.value,
    cozySkipUnchangedGeneration := cozyProjectConfig.value.boolean("generation.skip_unchanged").getOrElse(true),
    cozyWebDescriptorSync := cozyProjectConfig.value.boolean("generation.web_descriptor_sync").getOrElse(true),
    cozyProductionScaladoc := false,
    cozyDocumentationComposition := None,
    _production_scaladoc_enabled := {
      val enabled = cozyProductionScaladoc.value
      if (enabled) {
        val release = if (cozyPackaging.value == "car")
          CarPublicationCoordinate._component_release(cozyProjectMetadata.value, scalaBinaryVersion.value)._release
        else version.value
        validatePublishVersion(release, "cozyProductionScaladoc", expectsnapshot = false)
      }
      enabled
    },
    Compile / packageDoc / publishArtifact := _production_scaladoc_enabled.value,

    cozyPackaging := CozyPackagingPolicy.resolve(cozyProjectMetadata.value).packaging,
    cozyWireStandardPublishTasks := {
      val packaging = cozyPackaging.value.trim.toLowerCase(java.util.Locale.ROOT)
      packaging == "car" || packaging == "sar"
    },
    cozyCarName := {
      val packaging = cozyPackaging.value.trim.toLowerCase(java.util.Locale.ROOT)
      if (packaging == "car" || packaging == "sar")
        CarPublicationCoordinate._component_release(
          cozyProjectMetadata.value,
          scalaBinaryVersion.value
        )._car_filename.stripSuffix(".car")
      else
        s"${moduleName.value}-${version.value}"
    },
    cozySarName := s"${moduleName.value}-${version.value}",
    cozySpiJars := Seq.empty,
    cozyCarDependencies := Seq.empty,
    cozyCarRepositories := {
      val configured = cozyProjectConfig.value.list("repositories.car")
      if (configured.nonEmpty) configured
      else {
        val home = file(sys.props.getOrElse("user.home", "."))
        val configuredwarehouse = cozyProjectConfig.value.value("warehouse.repository").toSeq.flatMap { repository =>
          _config_file(baseDirectory.value, Some(repository)).map { warehouse =>
            (warehouse / "repository" / "car").getCanonicalFile.getAbsolutePath
          }
        }
        (configuredwarehouse ++ Seq(
          (cozyLocalWarehouseDir.value / "repository" / "car").getAbsolutePath,
          (home / ".cncf" / "repository" / "car").getAbsolutePath,
          (home / ".cncf" / "cache" / "car").getAbsolutePath,
          "https://www.simplemodeling.org/repository/car"
        )).distinct
      }
    },
    cozySarExtensionJars := Seq.empty,
    cozyManifestMetadata := Map.empty,
    cozyLocalRepositoryDir := _config_file(baseDirectory.value, cozyProjectConfig.value.value("packaging.localRepositoryDir")).getOrElse(target.value / "cozy-repository"),
    cozyDistributionDir := _config_file(baseDirectory.value, cozyProjectConfig.value.value("distribution.repository")).orElse(_config_file(baseDirectory.value, cozyProjectConfig.value.value("warehouse.repository"))).getOrElse(target.value / "cozy-distribution"),
    cozyDistributionRequireReleaseVersion := cozyProjectConfig.value.boolean("distribution.require_release_version").getOrElse(true),
    cozyWarehouseDir := _config_file(baseDirectory.value, cozyProjectConfig.value.value("warehouse.repository")).getOrElse(cozyDistributionDir.value),
    cozyLocalWarehouseDir := localRepositoryDir(baseDirectory.value, cozyProjectConfig.value, file(sys.props.getOrElse("user.home", "."))),
    cozyWarehouseMavenCoordinates := {
      val configured = cozyProjectConfig.value.list("warehouse.maven.coordinates")
      if (configured.nonEmpty) configured
      else Seq(_default_maven_coordinate(organization.value, moduleName.value, crossPaths.value, scalaBinaryVersion.value, sbtPlugin.value, sbtBinaryVersion.value))
    },
    cozyWarehouseRepositoryArtifacts := cozyProjectConfig.value.list("warehouse.repository_artifacts.include"),
    cozyWarehouseRepositoryModules := {
      val configured = cozyProjectConfig.value.list("warehouse.repository_artifacts.modules")
      if (configured.nonEmpty) configured else Seq(cozyPublicationName.value.getOrElse(moduleName.value))
    },
    cozyWarehouseDownloadSamples := {
      val configured = cozyProjectConfig.value.list("warehouse.download.samples")
      if (configured.nonEmpty) configured else Seq(cozyPublicationName.value.getOrElse(moduleName.value))
    },
    cozyPublicationDir := _config_file(baseDirectory.value, cozyProjectConfig.value.value("publication.output")).getOrElse(target.value / "publish.d"),
    cozyPublicationKind := cozyProjectConfig.value.value("publication.kind"),
    cozyPublicationName := cozyProjectConfig.value.value("publication.name"),
    cozyPublicationTitle := cozyProjectConfig.value.value("publication.title"),
    cozyPublicationPath := publicationPath(cozyProjectConfig.value, cozyProjectMetadata.value),
    cozyPublicationSamplesDir := _config_file(baseDirectory.value, cozyProjectConfig.value.value("publication.samples_dir")),
    cozyCoursierChannelWarehouseDir := _config_file(baseDirectory.value, cozyProjectConfig.value.value("coursier.channel.warehouse")),
    cozyCoursierChannelPath := cozyProjectConfig.value.value("coursier.channel.path").getOrElse("repository/cozy/coursier-channel.json"),
    cozyCoursierChannelEntries := Seq.empty,
    cozyReviewEvidenceDir := target.value / "cbd-review" / "sbt-cozy",
    cozyReviewCiPolicy := SbtReviewCiPolicy.resolve(cozyProjectConfig.value, sys.env).fold(error => sys.error(s"[sbt-cozy] $error"), identity),
    cozyReviewCbdEndpoint := cozyProjectConfig.value.value("review.cbd.endpoint"),
    cozyReviewCozyProviderVersion :=
      cozyProjectConfig.value.value("review.cozy.provider_version")
        .orElse(cozyProjectMetadata.value.value("review.cozy.provider_version")),
    cozyGenerate := {
      val result = _generate_scala_sources.result.value
      val sourcedir = cozySourceDir.value
      val targetbase = target.value
      result match {
        case Value(files) => files
        case Inc(failure) =>
          if (CozyFileLoader.hasCmlSources(sourcedir) || CozyCarAbiEvidence.isDeclared(targetbase))
            CozyDelegatedGenerator.invalidateCarModel(targetbase)
          throw failure
      }
    },

    _generate_scala_sources := {
      val selection = CozyDevelopmentArtifactsPlugin._selection.value
      val generatorselection = selection.filter(_.generator.nonEmpty)
      val dependencyresolver = dependencyResolution.value
      val updateconfig = updateConfiguration.value
      val unresolved = (update / unresolvedWarningConfiguration).value
      val sourcedir = cozySourceDir.value
      val targetdir = cozyTargetDir.value
      val config = cozyConfig.value
      val backend = cozyGeneratorBackend.value.trim.toLowerCase
      val delegateprojectdir = cozyDelegateProjectDir.value
      val delegatecommand = cozyDelegateCommand.value
      val resolvedfiles = _cncf_generation_classpath.value
      val projectmetadata = cozyProjectMetadata.value
      val generationtarget = CozyGenerationVersionContract.requireGenerationTarget(
        projectmetadata,
        cozyGenerationTarget.value
      )
      val configuredversion = cozyDelegateCoursierVersion.value.
        map(CozyGenerationVersionContract.COZY_VERSION_KEY -> _).toMap
      val generationversions = CozyGenerationVersionContract.merge(
        projectmetadata,
        configuredversion ++ cozyGenerationVersionOverrides.value,
        generationtarget
      )
      val skipunchanged = generatorselection.isEmpty && cozySkipUnchangedGeneration.value &&
        generationversions.contains(CozyGenerationVersionContract.COZY_VERSION_KEY)
      val log = streams.value.log

      CozyConfigValidator.validate(config) match {
        case Right(_) =>
        case Left(message) => sys.error(s"[sbt-cozy] ${message}")
      }

      val cozyfiles = CozyFileLoader.load(sourcedir)
      val targetbase = target.value
      if (cozyfiles.isEmpty) {
        if (CozyCarAbiEvidence.isDeclared(targetbase))
          CozyDelegatedGenerator.invalidateCarModel(targetbase)
        else
          CozyDelegatedGenerator.clearModelMetadata(targetbase)
        CozyRuntimeAbiResources.clear(targetbase)
        log.debug(s"[sbt-cozy] no cozy sources found under ${sourcedir.getAbsolutePath}")
        Seq.empty
      } else {
        val runtimesettings =
          if (backend == "cozy" && generationtarget == "cncf") {
            val descriptor = CozyCncfRuntimeDescriptor.extractRequired(
              resolvedfiles,
              target.value / "sbt-cozy" / "cncf-runtime.yaml",
              _cncf_runtime_descriptor_selection.value
            )
            Map(
              "runtime.cncf.descriptor" -> descriptor.getAbsolutePath
            )
          } else {
            Map.empty[String, String]
          }
        val generationversionoverrides = generationversions ++ runtimesettings ++
          CarPublicationCoordinate._generation_settings(projectmetadata, scalaBinaryVersion.value)
        if (cozyWebDescriptorSync.value) {
          CozyWebDescriptorSync.sync(
            projectdir = baseDirectory.value,
            componentname = moduleName.value,
            cozyfiles = cozyfiles,
            log = log
          )
        }
        val statefile = target.value / "sbt-cozy" / "generation-state.properties"
        val currentinputs = CozyGenerationState.capture(sourcedir, cozyfiles, backend, config, generationversionoverrides)
        val currentoutputs = CozyGenerationState.currentoutputs(targetdir)
        val sideoutputsavailable =
          backend != "cozy" ||
            (
              CozyDelegatedGenerator.hasModelMetadata(target.value, cozyfiles.size) &&
                CozyRuntimeAbiResources.isAvailable(target.value) &&
                (generationtarget == "library" || CozyDelegatedGenerator.hasGenerationProvenance(target.value))
            )

        if (skipunchanged && sideoutputsavailable && CozyGenerationState.isUpToDate(statefile, currentinputs, currentoutputs)) {
          log.info(s"[sbt-cozy] skipped generation; CML timestamps unchanged (${currentoutputs.size} source(s) reused)")
          currentoutputs
        } else {
        if (skipunchanged && !sideoutputsavailable)
          log.info("[sbt-cozy] regenerating because required CML model metadata side output is unavailable")
        if (cozyfiles.exists(CozyFileLoader.isCmlSource) || CozyCarAbiEvidence.isDeclared(targetbase))
          CozyDelegatedGenerator.invalidateCarModel(targetbase)
        backend match {
          case "cozy" =>
            if (config != CozyConfig.default) {
              log.warn("[sbt-cozy] cozy backend ignores cozyConfig options; using cozy modeler defaults")
            }
            val generated = generatorselection match {
              case Some(input) =>
                val resolved = CozyDevelopmentArtifactOverlay.resolveGenerator(input, dependencyresolver, updateconfig, unresolved, log)
                CozyDelegatedGenerator.generateSelected(input, resolved, sourcedir, cozyfiles, targetdir,
                  target.value, baseDirectory.value, generationversionoverrides, log)
              case None => CozyDelegatedGenerator.generate(
              sourcedir = sourcedir,
              cozyfiles = cozyfiles,
              targetdir = targetdir,
              targetbasedir = target.value,
              basedir = baseDirectory.value,
              delegateprojectdir = delegateprojectdir,
              delegatecommand = delegatecommand,
              settings = generationversionoverrides,
              log = log
            )
            }
            if (generatorselection.nonEmpty) IO.delete(statefile)
            else CozyGenerationState.write(statefile, currentinputs)
            generated
          case "legacy" =>
            if (generatorselection.nonEmpty) sys.error("[sbt-cozy] selected development generation requires the cozy backend")
            CozyDelegatedGenerator.clearModelMetadata(targetbase)
            CozyRuntimeAbiResources.clear(targetbase)
            val model = _parse_validated_model(cozyfiles)
            val generated = CozyGenerator.generate(model, targetdir, config)
            log.info(s"[sbt-cozy] generated ${generated.size} Scala source(s) using legacy backend")
            CozyGenerationState.write(statefile, currentinputs)
            generated
          case other =>
            sys.error(s"[sbt-cozy] invalid cozyGeneratorBackend '${other}'. expected 'cozy' or 'legacy'")
        }
        }
      }
    },

    cozySourceArchive := {
      val output = target.value / "cozy" / "component-source-archive.json"
      CozySbtBridge.writeComponentSourceArchive(
        projectDir = baseDirectory.value,
        output = output,
        baseDir = baseDirectory.value,
        delegateProjectDir = cozyDelegateProjectDir.value,
        delegateCommand = cozyDelegateCommand.value,
        log = streams.value.log
      )
      if (!output.isFile)
        sys.error(s"[sbt-cozy] component source archive was not created: ${output.getAbsolutePath}")
      output
    },

    cozyReleaseSourceArchive := {
      val policy = CozyReleaseSourcePolicy.resolve(cozyProjectMetadata.value).getOrElse(
        sys.error("[sbt-cozy] cozyReleaseSourceArchive requires packaging.car.release_source.mode and license")
      )
      val output = target.value / "cozy" / "release-source"
      val dependencies = (Compile / update).value.allModules
        .map(module => s"${module.organization}:${module.name}:${module.revision}")
        .distinct
        .sorted
      val generators = (
        cozyProjectMetadata.value.value("build.cozyVersion").map(version => s"org.simplemodeling:cozy:$version").toSeq ++
          Seq(s"backend:${cozyGeneratorBackend.value}")
      ).distinct.sorted
      CozySbtBridge.writeComponentReleaseSource(
        projectdir = baseDirectory.value,
        output = output,
        mode = policy.mode,
        license = policy.license,
        managedmainsources = (Compile / managedSources).value,
        managedmainroots = (Compile / managedSourceDirectories).value,
        managedtestsources = (Test / managedSources).value,
        managedtestroots = (Test / managedSourceDirectories).value,
        compilescalacoptions = (Compile / scalacOptions).value,
        testscalacoptions = (Test / scalacOptions).value,
        dependencies = dependencies,
        generators = generators,
        verifyexisting = output.exists(),
        basedir = baseDirectory.value,
        delegateprojectdir = cozyDelegateProjectDir.value,
        delegatecommand = cozyDelegateCommand.value,
        log = streams.value.log
      )
      if (!(output / "release-source-manifest.json").isFile)
        sys.error(s"[sbt-cozy] release-source staging was not created: ${output.getAbsolutePath}")
      output
    },

    cozyScaladocArchive := Def.taskDyn {
      val staging = target.value / "cozy" / "scaladoc"
      CozyScaladocArchive.requirePublicOptions((Compile / scalacOptions).value)
      Def.task {
        val documentation = (Compile / doc).value
        CozyScaladocArchive.stage(documentation, staging)
      }
    }.value,

    cozyComponentApiJar := {
      val log = streams.value.log
      val descriptor = target.value / "cozy" / "component-api-descriptor.json"
      val mainjar = (Compile / packageBin).value
      if (!descriptor.isFile) {
        None
      } else {
        val output = target.value / "cozy" / "spi" / s"${moduleName.value}-api.jar"
        IO.createDirectory(output.getParentFile)
        CozySbtBridge.buildComponentApiJar(
          output = output,
          mainjar = mainjar,
          descriptor = descriptor,
          basedir = baseDirectory.value,
          delegateprojectdir = cozyDelegateProjectDir.value,
          delegatecommand = cozyDelegateCommand.value,
          log = log
        )
        Option(output).filter(_.isFile)
      }
    },

    cozyResolvedCarFiles := {
      val dependencies = cozyCarDependencies.value
      val repositories = cozyCarRepositories.value
      val carcache = target.value / "cozy" / "car-cache"
      val scoped = CozyDevelopmentArtifactsPlugin._car_selection.value.map(_.repository.resolve("car").toFile)
      dependencies.map(CarDependencyResolver.resolve(_, repositories, carcache, scoped))
    },

    cozyResolvedCarRuntimeJars := {
      val dependencies = cozyCarDependencies.value
      val cars = cozyResolvedCarFiles.value
      if (dependencies.size != cars.size)
        sys.error(
          s"[sbt-cozy] resolved CAR count mismatch: dependencies=${dependencies.size} archives=${cars.size}"
        )
      CarRuntimeClasspathResolver.resolve(
        dependencies.zip(cars),
        target.value / "cozy" / "car-runtime-dependencies",
        streams.value.log
      )
    },

    cozyResolvedComponentApiJars := Def.taskDyn {
      val dependencies = cozyCarDependencies.value
      if (!ComponentApiDependencyResolution.isRequired(dependencies)) {
        Def.task(Seq.empty[File])
      } else {
        Def.task {
          val _ = cozyGenerate.value
          val targetdir = target.value
          val basedir = baseDirectory.value
          val delegateprojectdir = cozyDelegateProjectDir.value
          val delegatecommand = cozyDelegateCommand.value
          val log = streams.value.log
          val descriptor = targetdir / "cozy" / "component-api-descriptor.json"
          if (!descriptor.isFile)
            sys.error(s"[sbt-cozy] component API descriptor is unavailable after generation: ${descriptor.getAbsolutePath}")
          val cars = cozyResolvedCarFiles.value
          val outputdir = targetdir / "cozy" / "component-api-dependencies"
          val assemblydescriptor = Option(basedir / "src" / "main" / "car" / "assembly-descriptor.yaml").filter(_.isFile)
          if (assemblydescriptor.isEmpty)
            sys.error("[sbt-cozy] cozyCarDependencies requires src/main/car/assembly-descriptor.yaml with matching component coordinates")
          CozySbtBridge.resolveComponentApiDependencies(
            consumerdescriptor = descriptor,
            dependencies = dependencies.zip(cars),
            outputdir = outputdir,
            assemblydescriptor = assemblydescriptor,
            basedir = basedir,
            delegateprojectdir = delegateprojectdir,
            delegatecommand = delegatecommand,
            log = log
          )
          (outputdir ** "*.jar").get.filter(_.isFile).sortBy(_.getAbsolutePath)
        }
      }
    }.value,

    Compile / unmanagedJars ++= cozyResolvedComponentApiJars.value.map(Attributed.blank),

    cozyBuildCar := Def.taskDyn {
      val projectmetadata = cozyProjectMetadata.value
      val documentationtask: Def.Initialize[Task[Option[File]]] =
        if (_production_scaladoc_enabled.value) Def.task[Option[File]] {
          val staging = cozyScaladocArchive.value
          val documentationjar = (Compile / packageDoc).value
          if (!documentationjar.isFile)
            sys.error(s"[sbt-cozy] ScalaDoc JAR was not created: $documentationjar")
          Some(staging)
        }
        else Def.task[Option[File]] { None }
      // A composition selects a Documentation child, never the primary CAR.
      // Omitted documentation must not inspect a stale stage or composition.
      val composition = if (_production_scaladoc_enabled.value) cozyDocumentationComposition.value else None
      val releasesourcetask: Def.Initialize[Task[Option[(File, CozyReleaseSourceVerification)]]] =
        CozyReleaseSourcePolicy.resolve(projectmetadata) match {
          case None => Def.task[Option[(File, CozyReleaseSourceVerification)]] { None }
          case Some(policy) => Def.task[Option[(File, CozyReleaseSourceVerification)]] {
            val managedmainsources = (Compile / managedSources).value
            val managedmainroots = (Compile / managedSourceDirectories).value
            val managedtestsources = (Test / managedSources).value
            val managedtestroots = (Test / managedSourceDirectories).value
            val compilescalacoptions = (Compile / scalacOptions).value
            val testscalacoptions = (Test / scalacOptions).value
            val modules = (Compile / update).value.allModules
            val backend = cozyGeneratorBackend.value
            val targetdir = target.value
            val projectdir = baseDirectory.value
            val delegateprojectdir = cozyDelegateProjectDir.value
            val delegatecommand = cozyDelegateCommand.value
            val log = streams.value.log
            val output = targetdir / "cozy" / "release-source"
            val dependencies = modules
              .map(module => s"${module.organization}:${module.name}:${module.revision}")
              .distinct
              .sorted
            val generators = (
              projectmetadata.value("build.cozyVersion").map(version => s"org.simplemodeling:cozy:$version").toSeq ++
                Seq(s"backend:$backend")
            ).distinct.sorted
            CozySbtBridge.writeComponentReleaseSource(
              projectdir = projectdir,
              output = output,
              mode = policy.mode,
              license = policy.license,
              managedmainsources = managedmainsources,
              managedmainroots = managedmainroots,
              managedtestsources = managedtestsources,
              managedtestroots = managedtestroots,
              compilescalacoptions = compilescalacoptions,
              testscalacoptions = testscalacoptions,
              dependencies = dependencies,
              generators = generators,
              verifyexisting = output.exists(),
              basedir = projectdir,
              delegateprojectdir = delegateprojectdir,
              delegatecommand = delegatecommand,
              log = log
            )
            Some(output -> CozyReleaseSourceVerification(
              managedmainsources,
              managedmainroots,
              managedtestsources,
              managedtestroots,
              compilescalacoptions,
              testscalacoptions,
              dependencies,
              generators
            ))
          }
        }
      Def.task {
        val releasesource = releasesourcetask.value
        val sourcedir = cozySourceDir.value
        val log = streams.value.log
        val scaladoc = documentationtask.value
        val publication = CarPublicationCoordinate._project(
          cozyProjectMetadata.value,
          scalaBinaryVersion.value,
          target.value,
          cozyWarehouseDir.value
        )
        val archive = publication.archive

        val mainjar = (Compile / packageBin).value
        val classpathjars = (Compile / dependencyClasspath).value
          .map(_.data)
          .filter(file => file.isFile && file.getName.endsWith(".jar"))
        val sourcepackaging = CozySourceBuildPackaging.select(
          cozyCncfRuntimeArtifactInput.value,
          cozyProjectMetadata.value
        )
        val libjars = sourcepackaging.libraryJars(classpathjars)
          .filterNot(_.getAbsolutePath == mainjar.getAbsolutePath)
          .distinct
          .sortBy(_.getName)
        val generatedapijar = cozyComponentApiJar.value.toSeq
        val spijars = (generatedapijar ++ cozySpiJars.value)
          .filter(file => file.isFile && file.getName.endsWith(".jar"))
          .distinct
          .sortBy(_.getName)
        val componentapidescriptor = Option(target.value / "cozy" / "component-api-descriptor.json").filter(_.isFile)
        val modelmetadata = CozyDelegatedGenerator.modelMetadataFiles(target.value)
        val hascmlstylesnapshot = modelmetadata.exists(CozyManifestMetadata.hasCmlStyleSnapshot)
        val abimanifestoutput = CozyCarAbiEvidence.abiFile(target.value)
        if (!CozyFileLoader.hasCmlSources(sourcedir) && abimanifestoutput.isFile)
          IO.delete(abimanifestoutput)
        val packagingmetadata = CozyManifestMetadata.from(
          cozyManifestMetadata.value,
          publication.release.identity.mavenArtifactId(),
          publication.release._release,
          hascmlstylesnapshot
        )
        CozySbtBridge.packageCar(
          archive = archive,
          mainjar = mainjar,
          libjars = libjars,
          spijars = spijars,
          componentapidescriptor = componentapidescriptor,
          modelmetadata = modelmetadata,
          abimanifestoutput = abimanifestoutput,
          projectdir = baseDirectory.value,
          name = publication.release.identity.mavenArtifactId(),
          version = publication.release._release,
          component = packagingmetadata.component,
          extensions = packagingmetadata.extensions,
          config = packagingmetadata.config,
          basedir = baseDirectory.value,
          delegateprojectdir = cozyDelegateProjectDir.value,
          delegatecommand = cozyDelegateCommand.value,
          log = log,
          scaladocdir = composition.flatMap(_ => scaladoc),
          releasesourcedir = releasesource.map(_._1),
          releasesourceverification = releasesource.map(_._2),
          sourceBuildVersions = sourcepackaging.sourceversions,
          composition = composition,
          cmlSourceDir = _cml_source_selection(baseDirectory.value, sourcedir, cozyProjectConfig.value)
        )

        streams.value.log.info(s"[sbt-cozy] built CAR: ${archive.getAbsolutePath}")
        archive
      }
    }.value,

    cozyBuildCAR := cozyBuildCar.value,

    cozyBuildSar := {
      val sourcedir = cozySourceDir.value
      val sarsources = CozyFileLoader.loadSarSources(sourcedir)
      val log = streams.value.log
      if (sarsources.isEmpty) {
        sys.error(s"[sbt-cozy] no subsystem sources found under ${sourcedir.getAbsolutePath}; SAR requires descriptor or cozy definition sources")
      }
      val archive = target.value / s"${cozySarName.value}.sar"
      val subsystemsources = sarsources.map(file => file -> CozyPackaging.relativepath(sourcedir, file))
      val extensionjars = cozySarExtensionJars.value
        .filter(file => file.isFile && file.getName.endsWith(".jar"))
        .distinct
        .sortBy(_.getName)
      val applicationconf = (Compile / resourceDirectory).value / "application.conf"

      CozySbtBridge.packageSar(
        archive = archive,
        sourcedir = sourcedir,
        sourceFiles = subsystemsources.map(_._2),
        extensionJars = extensionjars,
        applicationConf = if (applicationconf.exists()) Some(applicationconf) else None,
        basedir = baseDirectory.value,
        delegateprojectdir = cozyDelegateProjectDir.value,
        delegatecommand = cozyDelegateCommand.value,
        log = log
      )

      streams.value.log.info(s"[sbt-cozy] built SAR: ${archive.getAbsolutePath}")
      archive
    },

    cozyBuildSAR := cozyBuildSar.value,

    cozyPublishCar := Def.taskDyn {
      val warehouse = cozyWarehouseDir.value
      val publication = CarPublicationCoordinate._project(
        cozyProjectMetadata.value,
        scalaBinaryVersion.value,
        target.value,
        warehouse
      )
      validatePublishVersion(publication.release._release, "cozyPublishCar", expectsnapshot = false)
      Def.task {
        val archive = cozyBuildCar.value
        val modelmetadata = Option(target.value / "cozy" / "model-metadata.json").filter(_.isFile)
        CozySbtBridge.publishCar(
          projectdir = baseDirectory.value,
          warehousedir = warehouse,
          name = publication.release.identity.mavenArtifactId(),
          version = publication.release._release,
          archive = archive,
          modelmetadata = modelmetadata,
          localpublication = false,
          basedir = baseDirectory.value,
          delegateprojectdir = cozyDelegateProjectDir.value,
          delegatecommand = cozyDelegateCommand.value,
          log = streams.value.log
        )
        streams.value.log.info(s"[sbt-cozy] published Car to ${publication.destination.getAbsolutePath}")
        publication.destination
      }
    }.value,

    cozyPublishCAR := cozyPublishCar.value,

    cozyPublishSar := Def.taskDyn {
      validatePublishVersion(version.value, "cozyPublishSar", expectsnapshot = false)
      Def.task {
        val archive = cozyBuildSar.value
        val artifactname = cozyPublicationName.value.getOrElse(moduleName.value)
        val destination = _repository_artifact_destination(cozyWarehouseDir.value, "sar", artifactname, version.value)
        CozySbtBridge.publishSar(
          projectdir = baseDirectory.value,
          warehousedir = cozyWarehouseDir.value,
          name = artifactname,
          version = version.value,
          archive = archive,
          localpublication = false,
          basedir = baseDirectory.value,
          delegateprojectdir = cozyDelegateProjectDir.value,
          delegatecommand = cozyDelegateCommand.value,
          log = streams.value.log
        )
        streams.value.log.info(s"[sbt-cozy] published Sar to ${destination.getAbsolutePath}")
        destination
      }
    }.value,

    cozyPublishSAR := cozyPublishSar.value,

    cozyPublishLocalCar := Def.taskDyn {
      _publish_local_car(cozyLocalWarehouseDir.value, None)
    }.value,

    CozyDevelopmentArtifactsPlugin._publish_scoped_car := Def.taskDyn {
      val selection = CozyDevelopmentArtifactsPlugin._car_selection.value
        .getOrElse(sys.error("Scoped CAR publication requires its producer input"))
      if (cozyPackaging.value != "car") sys.error("Scoped CAR publication requires a CAR project")
      _publish_local_car(selection.warehouse, Some(selection))
    }.value,

    cozyPublishLocalSar := Def.taskDyn {
      validatePublishVersion(version.value, "cozyPublishLocalSar", expectsnapshot = true)
      Def.task {
        val archive = cozyBuildSar.value
        val artifactname = cozyPublicationName.value.getOrElse(moduleName.value)
        val localwarehouse = cozyLocalWarehouseDir.value
        val destination = _repository_artifact_destination(localwarehouse, "sar", artifactname, version.value)
        CozySbtBridge.publishSar(
          projectdir = baseDirectory.value,
          warehousedir = localwarehouse,
          name = artifactname,
          version = version.value,
          archive = archive,
          localpublication = true,
          basedir = baseDirectory.value,
          delegateprojectdir = cozyDelegateProjectDir.value,
          delegatecommand = cozyDelegateCommand.value,
          log = streams.value.log
        )
        streams.value.log.info(s"[sbt-cozy] published local Sar to ${destination.getAbsolutePath}")
        destination
      }
    }.value,

    publish := Def.taskDyn {
      if (!cozyWireStandardPublishTasks.value) {
        Classpaths.publishOrSkip(publishConfiguration, publish / skip)
      } else {
        publishTaskLabel(cozyPackaging.value, local = false) match {
          case "cozyPublishCar" => Def.task { val _ = cozyPublishCar.value; () }
          case "cozyPublishSar" => Def.task { val _ = cozyPublishSar.value; () }
        }
      }
    }.value,

    publishLocal := Def.taskDyn {
      if (!cozyWireStandardPublishTasks.value) {
        Classpaths.publishOrSkip(publishLocalConfiguration, publishLocal / skip)
      } else {
        publishTaskLabel(cozyPackaging.value, local = true) match {
          case "cozyPublishLocalCar" => Def.task { val _ = cozyPublishLocalCar.value; () }
          case "cozyPublishLocalSar" => Def.task { val _ = cozyPublishLocalSar.value; () }
        }
      }
    }.value,

    cozyDistributeCar := {
      val publication = CarPublicationCoordinate._project(
        cozyProjectMetadata.value,
        scalaBinaryVersion.value,
        target.value,
        cozyWarehouseDir.value
      )
      _validate_release_distribution(publication.release._release, cozyDistributionRequireReleaseVersion.value)
      val archive = cozyBuildCar.value
      IO.createDirectory(publication.destination.getParentFile)
      IO.copyFile(archive, publication.destination, preserveLastModified = true)
      streams.value.log.info(s"[sbt-cozy] distributed CAR to ${publication.destination.getAbsolutePath}")
      publication.destination
    },

    cozyDistributeCAR := cozyDistributeCar.value,

    cozyDistributeSar := {
      _validate_release_distribution(version.value, cozyDistributionRequireReleaseVersion.value)
      val archive = cozyBuildSar.value
      val destination = _repository_artifact_destination(cozyWarehouseDir.value, "sar", version.value, archive)
      IO.createDirectory(destination.getParentFile)
      IO.copyFile(archive, destination, preserveLastModified = true)
      streams.value.log.info(s"[sbt-cozy] distributed SAR to ${destination.getAbsolutePath}")
      destination
    },

    cozyDistributeSAR := cozyDistributeSar.value,

    cozyDistributeSamples := {
      _validate_release_distribution(version.value, cozyDistributionRequireReleaseVersion.value)
      val name = cozyPublicationName.value.getOrElse(moduleName.value)
      val publicationpath = cozyPublicationPath.value
      CozySbtBridge.distributeSamples(
        projectDir = baseDirectory.value,
        warehouseDir = cozyWarehouseDir.value,
        name = name,
        publicationPath = publicationpath,
        version = version.value,
        samplesDir = cozyPublicationSamplesDir.value,
        dryRun = false,
        basedir = baseDirectory.value,
        delegateprojectdir = cozyDelegateProjectDir.value,
        delegatecommand = cozyDelegateCommand.value,
        log = streams.value.log
      )
      val root = _sample_download_root(cozyWarehouseDir.value, name, publicationpath)
      val files = if (root.exists()) (root ** s"*-${version.value}.zip").get.sortBy(_.getAbsolutePath) else Seq.empty[File]
      streams.value.log.info(s"[sbt-cozy] distributed ${files.size} sample archive(s) under ${root.getAbsolutePath}")
      files
    },

    cozyPlanDistributeSamples := {
      val name = cozyPublicationName.value.getOrElse(moduleName.value)
      val publicationpath = cozyPublicationPath.value
      val samplesdir = cozyPublicationSamplesDir.value.getOrElse(baseDirectory.value / "samples")
      CozySbtBridge.distributeSamples(
        projectDir = baseDirectory.value,
        warehouseDir = cozyWarehouseDir.value,
        name = name,
        publicationPath = publicationpath,
        version = version.value,
        samplesDir = Some(samplesdir),
        dryRun = true,
        basedir = baseDirectory.value,
        delegateprojectdir = cozyDelegateProjectDir.value,
        delegatecommand = cozyDelegateCommand.value,
        log = streams.value.log
      )
      val root = _sample_download_root(cozyWarehouseDir.value, name, publicationpath)
      val planned = _planned_sample_archives(root, name, version.value, samplesdir)
      val warehousedir = cozyWarehouseDir.value
      val log = streams.value.log
      log.info("[sbt-cozy] planned sample archive tree:")
      sampleArchiveTreeLines(warehousedir, root, planned).foreach { line =>
        log.info(s"[sbt-cozy] ${line}")
      }
      log.info(s"[sbt-cozy] planned ${planned.size} sample archive path(s)")
      planned
    },

    cozyDistribute := Def.taskDyn[File] {
      cozyPackaging.value.trim.toLowerCase(java.util.Locale.ROOT) match {
        case "car" => cozyDistributeCar
        case "sar" => cozyDistributeSar
        case "sample-multi" => Def.task { sys.error("[sbt-cozy] cozyDistributeSamples must be used for sample-multi because it can produce multiple archives"): File }
        case other => Def.task { sys.error(s"[sbt-cozy] invalid cozyPackaging '${other}'. expected 'car', 'sar', or 'sample-multi'"): File }
      }
    }.value,

    cozyPublishProject := {
      val out = cozyPublicationDir.value
      CozySbtBridge.publishProject(
        projectDir = baseDirectory.value,
        savedir = out,
        kind = cozyPublicationKind.value,
        name = cozyPublicationName.value.getOrElse(moduleName.value),
        title = cozyPublicationTitle.value,
        publicationPath = cozyPublicationPath.value,
        organization = organization.value,
        version = version.value,
        scalaVersion = scalaVersion.value,
        sbtVersion = appConfiguration.value.provider.id.version,
        basedir = baseDirectory.value,
        delegateprojectdir = cozyDelegateProjectDir.value,
        delegatecommand = cozyDelegateCommand.value,
        log = streams.value.log
      )
      streams.value.log.info(s"[sbt-cozy] generated publication sources: ${out.getAbsolutePath}")
      out
    },

    cozyIndexWarehouse := {
      val out = cozyPublicationDir.value
      CozySbtBridge.indexWarehouse(
        warehouseDir = cozyWarehouseDir.value,
        savedir = out,
        name = cozyPublicationName.value.getOrElse(moduleName.value),
        title = cozyPublicationTitle.value,
        mavenCoordinates = cozyWarehouseMavenCoordinates.value,
        repositoryArtifacts = cozyWarehouseRepositoryArtifacts.value,
        repositoryModules = cozyWarehouseRepositoryModules.value,
        downloadSamples = cozyWarehouseDownloadSamples.value,
        basedir = baseDirectory.value,
        delegateprojectdir = cozyDelegateProjectDir.value,
        delegatecommand = cozyDelegateCommand.value,
        log = streams.value.log
      )
      streams.value.log.info(s"[sbt-cozy] indexed warehouse metadata into: ${out.getAbsolutePath}")
      out
    },

    cozyPublishCoursierChannel := {
      publishCoursierChannelFile(
        warehouse = cozyCoursierChannelWarehouseDir.value.getOrElse(coursierChannelWarehouseDir(publishTo.value, cozyWarehouseDir.value)),
        channelpath = cozyCoursierChannelPath.value,
        entries = cozyCoursierChannelEntries.value,
        log = streams.value.log
      )
    },

    cozyRuntimeClasspathFile := {
      val out = target.value / "cncf.d" / "runtime-classpath.txt"
      val classpath = (Compile / fullClasspath).value
        .map(_.data.getAbsoluteFile)
        .distinct
        .map(_.getAbsolutePath)
      IO.createDirectory(out.getParentFile)
      IO.writeLines(out, classpath)
      streams.value.log.info(s"[sbt-cozy] wrote runtime classpath file: ${out.getAbsolutePath}")
      out
    },

    cozyDevelopmentRuntimeManifest := {
      val result = _prepare_development_runtime_manifest.result.value
      val targetbase = target.value
      val selected = _cml_source_selection(baseDirectory.value, cozySourceDir.value, cozyProjectConfig.value)
      result match {
        case Value(manifest) => manifest
        case Inc(failure) =>
          if (selected.nonEmpty || CozyCarAbiEvidence.isDeclared(targetbase))
            CozyCarAbiEvidence.invalidateRuntimeManifest(targetbase)
          throw failure
      }
    },

    _prepare_development_runtime_manifest := {
      val targetbase = target.value
      val sourcedir = cozySourceDir.value
      val out = CozyCarAbiEvidence.runtimeManifest(targetbase)
      CozySbtBridge.prepareDevelopmentRuntimeEvidence(
        projectDir = baseDirectory.value,
        runtimeClasspathFile = cozyRuntimeClasspathFile.value,
        output = out,
        baseDir = baseDirectory.value,
        delegateProjectDir = cozyDelegateProjectDir.value,
        delegateCommand = cozyDelegateCommand.value,
        log = streams.value.log,
        cmlSourceDir = _cml_source_selection(baseDirectory.value, sourcedir, cozyProjectConfig.value)
      )
      if (CozyFileLoader.hasCmlSources(sourcedir))
        CozyCarAbiEvidence.requireGenerated(targetbase, out)
      streams.value.log.info(s"[sbt-cozy] wrote development runtime manifest: ${out.getAbsolutePath}")
      out
    },

    cozyRuntimeEvidenceFiles := {
      val classpath = cozyRuntimeClasspathFile.value
      val manifest = cozyDevelopmentRuntimeManifest.value
      val descriptor = target.value / "cncf.d" / "component-descriptor.json"
      val carrier = target.value / "cncf.d" / "component-knowledge.json"
      if (!descriptor.isFile)
        sys.error(s"[sbt-cozy] development runtime descriptor was not generated: ${descriptor.getAbsolutePath}")
      if (carrier.exists && !carrier.isFile)
        sys.error(s"[sbt-cozy] development Component knowledge carrier is not a file: ${carrier.getAbsolutePath}")
      val abi =
        if (CozyFileLoader.hasCmlSources(cozySourceDir.value))
          Vector(CozyCarAbiEvidence.requireGenerated(target.value, manifest))
        else
          Vector.empty
      (Seq(classpath, descriptor) ++ Option(carrier).filter(_.isFile) ++ abi) :+ manifest
    },

    cozyPrepareRuntime := {
      val _ = (Compile / compile).value
      cozyRuntimeEvidenceFiles.value
      cozyRuntimeClasspathFile.value
    },

    cozyReviewSbtEvidence := Def.taskDyn {
      if (cozyPackaging.value.trim.equalsIgnoreCase("car"))
        Def.task {
          _write_sbt_review_evidence(
            _task_result((cozyGenerate).result.value),
            _task_result((Compile / compile).result.value),
            _task_result((Test / test).result.value),
            _task_result((Compile / update).result.value),
            _task_result(cozyBuildCar.result.value),
            cozyReviewEvidenceDir.value,
            organization.value,
            moduleName.value,
            version.value,
            streams.value.log
          )
        }
      else
        Def.task {
          _write_sbt_review_evidence(
            _task_result((cozyGenerate).result.value),
            _task_result((Compile / compile).result.value),
            _task_result((Test / test).result.value),
            _task_result((Compile / update).result.value),
            "not-applicable",
            cozyReviewEvidenceDir.value,
            organization.value,
            moduleName.value,
            version.value,
            streams.value.log
          )
        }
    }.value,

    cozyReviewSubmit := {
      val endpoint = cozyReviewCbdEndpoint.value.getOrElse(sys.error("[sbt-cozy] configure review.cbd.endpoint before cozyReviewSubmit"))
      val cipolicy = cozyReviewCiPolicy.value
      cipolicy.validateEndpoint(endpoint).fold(error => sys.error(s"[sbt-cozy] $error"), identity)
      cipolicy.validateProviderKinds(SbtReviewCiPolicy.LOCAL_DETERMINISTIC_PROVIDER_KINDS).fold(error => sys.error(s"[sbt-cozy] $error"), identity)
      val directory = cozyReviewEvidenceDir.value
      val _ = cozyReviewSbtEvidence.value
      val artifacts = SbtReviewEvidenceArtifacts(
        IO.read(directory / "provider-descriptor.json").trim,
        IO.read(directory / "provider-request.json").trim,
        IO.read(directory / "evidence-bundle.json").trim
      )
      val cozyrequest = SbtCarReviewClient.cozyProviderRequest(artifacts.request).fold(error => sys.error(s"[sbt-cozy] $error"), identity)
      val response = SbtCarReviewClient.submit(
        baseDirectory.value,
        cozyrequest,
        cozyReviewCozyProviderVersion.value.getOrElse(sys.error("[sbt-cozy] configure review.cozy.provider_version before cozyReviewSubmit")),
        artifacts,
        new SbtCozyCommandReviewTransport(cozyDelegateCommand.value),
        new SbtCbdReviewWireTransport(new SbtCbdReviewHttpEndpoint(endpoint))
      ).fold(error => sys.error(s"[sbt-cozy] $error"), identity)
      val outputs = SbtReviewCiArtifactMaterializer.write(directory, response).fold(error => sys.error(s"[sbt-cozy] $error"), identity)
      streams.value.log.info(s"[sbt-cozy] wrote CBD canonical Review response: ${outputs.canonicalJson.getAbsolutePath}")
      outputs.canonicalJson
    },

    cozyReviewCanonicalJson := cozyReviewSubmit.value,

    cozyReviewAttestation := {
      val _ = cozyReviewCanonicalJson.value
      val output = cozyReviewCanonicalJson.value.getParentFile / SbtReviewCiArtifactMaterializer.ATTESTATION_FILE
      if (!output.isFile) sys.error(s"[sbt-cozy] missing canonical Review attestation artifact: ${output.getAbsolutePath}")
      output
    },

    cozyReviewArtifactManifest := {
      val output = cozyReviewCanonicalJson.value.getParentFile / SbtReviewCiArtifactMaterializer.MANIFEST_FILE
      if (!output.isFile) sys.error(s"[sbt-cozy] missing CBD Review artifact manifest: ${output.getAbsolutePath}")
      output
    },

    cozyReviewReportMarkdown := {
      val output = cozyReviewCanonicalJson.value.getParentFile / SbtReviewCiArtifactMaterializer.MARKDOWN_FILE
      if (!output.isFile) sys.error(s"[sbt-cozy] missing canonical Review Markdown artifact: ${output.getAbsolutePath}")
      output
    },

    cozyReviewReportPdf := {
      val output = cozyReviewCanonicalJson.value.getParentFile / SbtReviewCiArtifactMaterializer.PDF_FILE
      if (!output.isFile) sys.error(s"[sbt-cozy] missing canonical Review PDF artifact: ${output.getAbsolutePath}")
      output
    },

    cozyReviewReportHtml := {
      val _ = cozyReviewCanonicalJson.value
      val output = cozyReviewCanonicalJson.value.getParentFile / SbtReviewCiArtifactMaterializer.HTML_FILE
      if (!output.isFile) sys.error(s"[sbt-cozy] missing canonical Review HTML artifact: ${output.getAbsolutePath}")
      output
    },

    cozyReviewReportSarif := {
      val _ = cozyReviewCanonicalJson.value
      val output = cozyReviewCanonicalJson.value.getParentFile / SbtReviewCiArtifactMaterializer.SARIF_FILE
      if (!output.isFile) sys.error(s"[sbt-cozy] missing canonical Review SARIF artifact: ${output.getAbsolutePath}")
      output
    },

    cozyReviewGate := {
      val manifest = cozyReviewArtifactManifest.value
      val gate = SbtReviewCiGate.fromManifest(manifest).fold(error => sys.error(s"[sbt-cozy] $error"), identity)
      if (gate.result != "pass") sys.error(s"[sbt-cozy] CBD Review gate did not pass: ${gate.result} (exit code ${gate.exitCode})")
    },

    cozyReviewPublish := Def.taskDyn[File] {
      reviewGatedTaskLabel(cozyPackaging.value, "publish") match {
        case "cozyPublishCar" => Def.task { val _ = cozyReviewGate.value; cozyPublishCar.value }
        case "cozyPublishSar" => Def.task { val _ = cozyReviewGate.value; cozyPublishSar.value }
      }
    }.value,

    cozyReviewDistribute := Def.taskDyn[File] {
      reviewGatedTaskLabel(cozyPackaging.value, "distribute") match {
        case "cozyDistributeCar" => Def.task { val _ = cozyReviewGate.value; cozyDistributeCar.value }
        case "cozyDistributeSar" => Def.task { val _ = cozyReviewGate.value; cozyDistributeSar.value }
      }
    }.value,

    Compile / sourceGenerators += cozyGenerate.taskValue,
    Compile / resourceGenerators += Def.task {
      cozyGenerate.value
      CozyRuntimeAbiResources.project(target.value, (Compile / resourceManaged).value)
    }.taskValue
  )

  private def _task_result[A](result: Result[A]): String = result match {
    case Value(_) => "succeeded"
    case Inc(_) => "failed"
  }

  private def _write_sbt_review_evidence(
    generation: String,
    compilation: String,
    tests: String,
    dependencies: String,
    carbuild: String,
    directory: File,
    organization: String,
    name: String,
    version: String,
    log: Logger
  ): File = {
    val rawresults = Vector(
      SbtReviewTaskResult("generation", generation),
      SbtReviewTaskResult("compilation", compilation),
      SbtReviewTaskResult("test", tests),
      SbtReviewTaskResult("dependency-resolution", dependencies),
      SbtReviewTaskResult("car-build", carbuild)
    )
    val aggregate = if (rawresults.exists(_.result == "failed")) "failed" else "succeeded"
    val targetidentity = SbtReviewEvidenceTarget(
      Option(organization).map(_.trim).filter(_.nonEmpty),
      name,
      version
    )
    val artifacts = SbtReviewEvidence.render(
      "review-sbt-cozy-" + java.util.UUID.randomUUID().toString,
      targetidentity,
      version,
      rawresults :+ SbtReviewTaskResult("task-result", aggregate)
    )
    val output = SbtReviewEvidence.write(directory, artifacts)
    log.info(s"[sbt-cozy] wrote provider-owned sbt Review evidence: ${output.getAbsolutePath}")
    output
  }

  private def _validate_release_distribution(version: String, requirereleaseversion: Boolean): Unit =
    if (requirereleaseversion && version.toUpperCase(java.util.Locale.ROOT).contains("SNAPSHOT"))
      sys.error(s"[sbt-cozy] release distribution rejects SNAPSHOT version: ${version}")

  private def _publish_local_car(warehouse: File,
    selection: Option[CozyDevelopmentArtifactOverlay.CarSelection]): Def.Initialize[Task[File]] = Def.taskDyn {
    val publication = CarPublicationCoordinate._project(
      cozyProjectMetadata.value,
      scalaBinaryVersion.value,
      target.value,
      warehouse
    )
    validatePublishVersion(publication.release._release, "cozyPublishLocalCar", expectsnapshot = true)
    selection.foreach(CozyDevelopmentArtifactOverlay.admitCar(_, publication.release))
    Def.task {
      val archive = cozyBuildCar.value
      val modelmetadata = Option(target.value / "cozy" / "model-metadata.json").filter(_.isFile)
      val basedir = baseDirectory.value
      val delegateprojectdir = cozyDelegateProjectDir.value
      val delegatecommand = cozyDelegateCommand.value
      val log = streams.value.log
      CozySbtBridge.publishCar(
        projectdir = basedir,
        warehousedir = warehouse,
        name = publication.release.identity.mavenArtifactId(),
        version = publication.release._release,
        archive = archive,
        modelmetadata = modelmetadata,
        localpublication = true,
        basedir = basedir,
        delegateprojectdir = delegateprojectdir,
        delegatecommand = delegatecommand,
        log = log
      )
      selection.foreach(CozyDevelopmentArtifactOverlay.recordCar(_, publication.destination))
      log.info(s"[sbt-cozy] published local Car to ${publication.destination.getAbsolutePath}")
      publication.destination
    }
  }

  private[cozy] def validatePublishVersion(version: String, taskname: String, expectsnapshot: Boolean): Unit = {
    val issnapshot = isSnapshotVersion(version)
    if (expectsnapshot && !issnapshot)
      sys.error(s"[sbt-cozy] ${taskname} requires a SNAPSHOT version; release version '${version}' must use cozyPublishCar/cozyPublishSar")
    else if (!expectsnapshot && issnapshot)
      sys.error(s"[sbt-cozy] ${taskname} rejects SNAPSHOT version '${version}'; use cozyPublishLocalCar/cozyPublishLocalSar during SNAPSHOT development")
  }

  private[cozy] def isSnapshotVersion(version: String): Boolean =
    version.toUpperCase(java.util.Locale.ROOT).contains("SNAPSHOT")

  private[cozy] def publishTaskLabel(packaging: String, local: Boolean): String =
    packaging.trim.toLowerCase match {
      case "car" => if (local) "cozyPublishLocalCar" else "cozyPublishCar"
      case "sar" => if (local) "cozyPublishLocalSar" else "cozyPublishSar"
      case other => sys.error(s"[sbt-cozy] invalid cozyPackaging '${other}'. expected 'car' or 'sar'")
    }

  private[cozy] def reviewGatedTaskLabel(packaging: String, operation: String): String =
    (packaging.trim.toLowerCase(java.util.Locale.ROOT), operation) match {
      case ("car", "publish") => "cozyPublishCar"
      case ("sar", "publish") => "cozyPublishSar"
      case ("car", "distribute") => "cozyDistributeCar"
      case ("sar", "distribute") => "cozyDistributeSar"
      case (_, "publish" | "distribute") => sys.error(s"[sbt-cozy] review-gated ${operation} requires cozyPackaging 'car' or 'sar'")
      case _ => sys.error(s"[sbt-cozy] invalid review-gated operation '$operation'")
    }

  private[cozy] def publicationPath(config: CozyProjectConfig, projectmetadata: CozyProjectConfig): Option[String] =
    config.value("publication.path").orElse(projectmetadata.value("project.path"))

  private[cozy] def localRepositoryDir(base: File, config: CozyProjectConfig, home: File): File =
    _config_file(base, config.value("local.repository")).
      orElse(_config_file(base, config.value("cncf.local.repository"))).
      getOrElse(home / ".cncf" / "local")

  private[cozy] def coursierChannelWarehouseDir(publishresolver: Option[Resolver], fallback: File): File =
    publishresolver.
      flatMap(coursierChannelRepositoryFile).
      map(coursierChannelWarehouseDirFromMavenRepository).
      getOrElse(fallback)

  private[cozy] def coursierChannelRepositoryFile(resolver: Resolver): Option[File] =
    resolver match {
      case m: MavenRepository =>
        val root = m.root
        if (root.startsWith("file:"))
          Some(new File(new java.net.URI(root)))
        else
          Some(file(root))
      case f: FileRepository =>
        f.patterns.artifactPatterns.headOption.flatMap { pattern =>
          val marker = "/[organisation]/"
          val index = pattern.indexOf(marker)
          if (index >= 0)
            Some(file(pattern.take(index)))
          else
            None
        }
      case _ =>
        None
    }

  private[cozy] def coursierChannelWarehouseDirFromMavenRepository(repository: File): File =
    repository.getCanonicalFile match {
      case canonical
          if canonical.getName == "maven" &&
            canonical.getParentFile != null &&
            canonical.getParentFile.getName == "repository" =>
        canonical.getParentFile.getParentFile
      case canonical if canonical.getName == "maven" =>
        canonical.getParentFile
      case canonical =>
        sys.error(
          s"[sbt-cozy] Coursier channel publish requires publishTo to point at a Maven repository " +
            s"under a warehouse, but got: ${canonical}"
        )
    }

  private[cozy] def coursierChannelJson(existing: Option[String], entries: Seq[org.goldenport.cozy.CozyCoursierChannelEntry]): String = {
    val incoming = entries.map(_.name).toSet
    val preserved = existing.toVector.flatMap(parseCoursierChannelEntries).filterNot { case (name, _) =>
      incoming.contains(name)
    }
    val rendered = preserved ++ entries.map(entry => entry.name -> renderCoursierChannelEntry(entry))
    _render_coursier_channel(rendered)
  }

  private[cozy] def parseCoursierChannelEntries(text: String): Vector[(String, String)] = {
    val source = text.trim
    if (source.isEmpty)
      Vector.empty
    else {
      val start = source.indexOf('{')
      val end = source.lastIndexOf('}')
      if (start < 0 || end <= start)
        sys.error("[sbt-cozy] invalid Coursier channel JSON: root object not found")
      var i = start + 1
      val entries = Vector.newBuilder[(String, String)]
      def _skip_ws_and_commas_(): Unit =
        while (i < end && (source.charAt(i).isWhitespace || source.charAt(i) == ',')) i += 1
      while (i < end) {
        _skip_ws_and_commas_()
        if (i < end) {
          if (source.charAt(i) != '"')
            sys.error(s"[sbt-cozy] invalid Coursier channel JSON near offset $i: expected entry name")
          val key = _read_json_string(source, i)
          i = key._2
          while (i < end && source.charAt(i).isWhitespace) i += 1
          if (i >= end || source.charAt(i) != ':')
            sys.error(s"[sbt-cozy] invalid Coursier channel JSON near offset $i: expected ':'")
          i += 1
          while (i < end && source.charAt(i).isWhitespace) i += 1
          if (i >= end || source.charAt(i) != '{')
            sys.error(s"[sbt-cozy] invalid Coursier channel JSON near offset $i: expected entry object")
          val valuestart = i
          i = _read_json_object_end(source, i)
          entries += key._1 -> source.substring(valuestart, i)
        }
      }
      entries.result()
    }
  }

  private[cozy] def renderCoursierChannelEntry(entry: org.goldenport.cozy.CozyCoursierChannelEntry): String = {
    val repositories = _render_json_string_array(entry.repositories)
    val dependencies = _render_json_string_array(entry.dependencies)
    s"""{
       |  "repositories": $repositories,
       |  "dependencies": $dependencies,
       |  "mainClass": "${_json_escape(entry.mainClass)}"
       |}""".stripMargin
  }

  private[cozy] def publishCoursierChannelFile(
    warehouse: File,
    channelpath: String,
    entries: Seq[org.goldenport.cozy.CozyCoursierChannelEntry],
    log: sbt.util.Logger
  ): File = {
    if (entries.isEmpty)
      sys.error("[sbt-cozy] cozyPublishCoursierChannel requires at least one cozyCoursierChannelEntries value")
    val target = warehouse / channelpath
    val existing =
      if (target.isFile)
        Some(IO.read(target))
      else
        None
    IO.createDirectory(target.getParentFile)
    IO.write(target, coursierChannelJson(existing, entries))
    log.info(s"[sbt-cozy] published Coursier channel entries ${entries.map(_.name).mkString(", ")} to ${target.getAbsolutePath}")
    target
  }

  private def _render_coursier_channel(entries: Seq[(String, String)]): String = {
    val rendered = entries.map { case (name, value) =>
      val lines = value.linesIterator.toVector
      val head = lines.headOption.getOrElse("{}")
      val tail = lines.drop(1).map { line =>
        val stripped = line.stripLeading
        if (stripped == "}")
          s"  $stripped"
        else
          s"    $stripped"
      }
      (s"""  "${_json_escape(name)}": $head""" +: tail).mkString("\n")
    }
    (Vector("{") ++ rendered.zipWithIndex.map { case (entry, index) =>
      if (index + 1 == rendered.length) entry else s"$entry,"
    } ++ Vector("}")).mkString("\n") + "\n"
  }

  private def _render_json_string_array(values: Seq[String]): String =
    values.map(value => s""""${_json_escape(value)}"""").mkString("[", ", ", "]")

  private def _read_json_string(source: String, start: Int): (String, Int) = {
    val out = new StringBuilder
    var i = start + 1
    var escaped = false
    var done = false
    while (i < source.length && !done) {
      val c = source.charAt(i)
      if (escaped) {
        out.append(c)
        escaped = false
      } else {
        c match {
          case '\\' => escaped = true
          case '"' => done = true
          case other => out.append(other)
        }
      }
      i += 1
    }
    if (!done)
      sys.error(s"[sbt-cozy] invalid Coursier channel JSON near offset $start: unterminated string")
    out.toString -> i
  }

  private def _read_json_object_end(source: String, start: Int): Int = {
    var i = start
    var depth = 0
    var instring = false
    var escaped = false
    var done = false
    while (i < source.length && !done) {
      val c = source.charAt(i)
      if (instring) {
        if (escaped)
          escaped = false
        else {
          c match {
            case '\\' => escaped = true
            case '"' => instring = false
            case _ => ()
          }
        }
      } else {
        c match {
          case '"' => instring = true
          case '{' => depth += 1
          case '}' =>
            depth -= 1
            if (depth == 0) done = true
          case _ => ()
        }
      }
      i += 1
    }
    if (!done)
      sys.error(s"[sbt-cozy] invalid Coursier channel JSON near offset $start: unterminated object")
    i
  }

  private def _json_escape(value: String): String =
    value.flatMap {
      case '\\' => "\\\\"
      case '"' => "\\\""
      case '\b' => "\\b"
      case '\f' => "\\f"
      case '\n' => "\\n"
      case '\r' => "\\r"
      case '\t' => "\\t"
      case c if c < ' ' => f"\\u${c.toInt}%04x"
      case c => c.toString
    }

  private def _sample_download_root(warehousedir: File, publicationname: String, publicationpath: Option[String]): File =
    warehousedir / "repository" / "download" / publicationpath.getOrElse(s"samples/${publicationname}")

  private def _planned_sample_archives(root: File, publicationname: String, version: String, samplesdir: File): Seq[File] = {
    val collection = root / version / s"${publicationname}-${version}.zip"
    val samples = _sample_project_dirs(samplesdir).map { sample =>
      val samplename = _sample_slug(sample.getName)
      root / version / samplename / s"${samplename}-${version}.zip"
    }
    (collection +: samples).sortBy(_.getAbsolutePath)
  }

  private def _sample_project_dirs(samplesdir: File): Seq[File] =
    if (!samplesdir.isDirectory)
      Seq.empty
    else
      Option(samplesdir.listFiles()).toSeq.flatten.
        filter(f => f.isDirectory && (f / "build.sbt").isFile).
        sortBy(_.getName)

  private def _sample_slug(value: String): String =
    value.toLowerCase(java.util.Locale.ROOT).
      replaceAll("[^a-z0-9]+", "-").
      stripPrefix("-").
      stripSuffix("-")

  private[cozy] def sampleArchiveTreeLines(warehousedir: File, root: File, files: Seq[File]): Seq[String] = {
    val rootlabel = _warehouse_relative_path(warehousedir, root)
    val paths = files.map(file => _relative_path(root, file).split('/').toVector.filter(_.nonEmpty))
    rootlabel +: _render_tree(_tree_nodes(paths), "")
  }

  private case class TreeNode(name: String, children: Vector[TreeNode])

  private def _tree_nodes(paths: Seq[Vector[String]]): Vector[TreeNode] =
    paths.filter(_.nonEmpty).groupBy(_.head).toVector.sortBy(_._1).map { case (name, group) =>
      TreeNode(name, _tree_nodes(group.map(_.tail)))
    }

  private def _render_tree(nodes: Vector[TreeNode], prefix: String): Vector[String] =
    nodes.zipWithIndex.flatMap { case (node, index) =>
      val last = index == nodes.length - 1
      val connector = if (last) "+-- " else "|-- "
      val childprefix = prefix + (if (last) "    " else "|   ")
      (prefix + connector + node.name) +: _render_tree(node.children, childprefix)
    }

  private def _warehouse_relative_path(warehousedir: File, file: File): String =
    _relative_path(warehousedir, file)

  private def _relative_path(base: File, file: File): String =
    base.toPath.toAbsolutePath.normalize().relativize(file.toPath.toAbsolutePath.normalize()).toString.replace('\\', '/')

  private def _repository_artifact_destination(root: File, kind: String, version: String, archive: File): File = {
    val module = _repository_artifact_module(archive, kind, version)
    _repository_artifact_destination(root, kind, module, version)
  }

  private def _repository_artifact_destination(root: File, kind: String, module: String, version: String): File =
    root / "repository" / kind / module / version / s"$module-$version.$kind"

  private def _repository_artifact_module(archive: File, kind: String, version: String): String = {
    val suffix = s".$kind"
    val base0 = archive.getName.stripSuffix(suffix)
    val versionsuffix = s"-$version"
    if (base0.endsWith(versionsuffix)) base0.substring(0, base0.length - versionsuffix.length) else base0
  }

  private def _default_maven_coordinate(
    organization: String,
    modulename: String,
    crosspaths: Boolean,
    scalabinaryversion: String,
    issbtplugin: Boolean,
    sbtbinaryversion: String
  ): String = {
    val artifact =
      if (issbtplugin) s"${modulename}_${scalabinaryversion}_${sbtbinaryversion}"
      else if (crosspaths) s"${modulename}_${scalabinaryversion}"
      else modulename
    s"$organization:$artifact"
  }

  private def _config_file(base: File, value: Option[String]): Option[File] =
    value.map { x =>
      val f =
        if (x == "~")
          file(sys.props.getOrElse("user.home", ".")).getAbsoluteFile
        else if (x.startsWith("~/"))
          file(sys.props.getOrElse("user.home", ".")).getAbsoluteFile / x.drop(2)
        else
          file(x)
      if (f.isAbsolute) f else base / f.getPath
    }

  private def _cml_source_selection(base: File, selected: File, config: CozyProjectConfig): Option[File] = {
    val candidates = Vector(selected, base / "src" / "main" / "cozy") ++
      _config_file(base, config.value("generation.source_dir"))
    if (candidates.distinct.exists(CozyFileLoader.hasCmlSources)) Some(selected) else None
  }

  private def _parse_validated_model(cozyfiles: Seq[File]): CozyModel = {
    val model = CozyParser.parseAll(cozyfiles) match {
      case Right(value) => value
      case Left(error)  => sys.error(error.render)
    }

    CozyModelValidator.validate(model) match {
      case Right(_) =>
      case Left(error) => sys.error(error.render)
    }

    model
  }
}

final case class CozyConfig(
  generateDerivedAggregates: Boolean = true,
  generateDerivedViews: Boolean = true,
  packagePrefix: Option[String] = None
) {
  def applyPackagePrefix(basePackage: String): String = packagePrefix match {
    case Some(prefix) => s"${prefix}.${basePackage}"
    case None => basePackage
  }
}

object CozyConfig {
  val default: CozyConfig = CozyConfig()
}

private[cozy] object CozyConfigValidator {
  def validate(config: CozyConfig): Either[String, Unit] = {
    config.packagePrefix match {
      case Some(prefix) if !_is_valid_package_name(prefix) =>
        Left(s"invalid packagePrefix '${prefix}'")
      case _ =>
        Right(())
    }
  }

  private def _is_valid_package_name(name: String): Boolean = {
    val SEGMENT_PATTERN = "^[A-Za-z_][A-Za-z0-9_]*$".r
    name.nonEmpty &&
    name.split("\\.", -1).toVector.forall(segment => SEGMENT_PATTERN.pattern.matcher(segment).matches())
  }
}

private[cozy] object CozyFileLoader {
  private val _accepted_extensions = Set(".cml", ".cozy", ".dox")
  private val _accepted_sar_descriptor_names = Set(
    "descriptor.json",
    "descriptor.yaml",
    "descriptor.yml",
    "descriptor.conf",
    "descriptor.hocon",
    "descriptor.xml",
    "subsystem-descriptor.json",
    "subsystem-descriptor.yaml",
    "subsystem-descriptor.yml",
    "subsystem-descriptor.conf",
    "subsystem-descriptor.hocon",
    "subsystem-descriptor.xml"
  )

  def load(sourcedir: File): Seq[File] = {
    if (!sourcedir.exists()) {
      Seq.empty
    } else {
      (sourcedir ** "*").get
        .filter(_.isFile)
        .filter(file => _accepted_extensions.exists(file.getName.endsWith))
        .sortBy(_.getAbsolutePath)
    }
  }

  def isCmlSource(source: File): Boolean =
    source.getName.endsWith(".cml")

  def hasCmlSources(sourceDir: File): Boolean =
    load(sourceDir).exists(isCmlSource)

  def loadSarSources(sourcedir: File): Seq[File] = {
    if (!sourcedir.exists()) {
      Seq.empty
    } else {
      (sourcedir ** "*").get
        .filter(_.isFile)
        .filter(file =>
          _accepted_extensions.exists(file.getName.endsWith) ||
            _accepted_sar_descriptor_names.contains(file.getName)
        )
        .sortBy(_.getAbsolutePath)
    }
  }
}

private[cozy] object CozyWebDescriptorSync {
  private final case class OperationForm(
    service: String,
    operation: String,
    operationtype: String,
    input: Option[String],
    settings: Map[String, String]
  ) {
    def selector(componentname: String): String =
      Vector(componentname, service, operation).map(_normalize_segment).mkString(".")

    def enabled: Boolean =
      !settings.get("form").exists(_.equalsIgnoreCase("false"))

    def explicitFormSelection: Boolean =
      settings.get("form").exists(_.equalsIgnoreCase("true"))

    def access(defaultaccess: Option[String]): Option[String] =
      settings.get("access").orElse(defaultaccess)
  }

  private final case class InputModel(attributes: Vector[Attribute])
  private final case class Attribute(name: String, datatype: String, multiplicity: String, settings: Map[String, String]) {
    def required: Boolean =
      multiplicity.trim.toLowerCase(java.util.Locale.ROOT) match {
        case "1" | "one" => true
        case _ => false
      }

    def controlType: String =
      settings.get("control").getOrElse {
        datatype.trim.toLowerCase(java.util.Locale.ROOT) match {
          case "uri" | "url" => "url"
          case _ => "text"
        }
      }
  }

  private final case class Model(
    defaultformaccess: Option[String],
    defaultstayonerror: Option[String],
    operations: Vector[OperationForm],
    inputs: Map[String, InputModel]
  )

  def sync(
    projectdir: File,
    componentname: String,
    cozyfiles: Seq[File],
    log: Logger
  ): Unit = {
    val model = _parse(cozyfiles)
    val descriptor = projectdir / "src" / "main" / "web-inf" / "form.yaml"
    val current = if (descriptor.isFile) IO.read(descriptor) else ""
    val existingselectors = _form_block_selectors(current)
    val enabled = model.operations.filter { op =>
      op.enabled && (op.explicitFormSelection || !existingselectors.contains(op.selector(componentname)))
    }
    val generated = enabled.map(_operation_block(componentname, _, model)).toMap
    if (generated.nonEmpty || model.defaultformaccess.nonEmpty || model.defaultstayonerror.nonEmpty) {
      val updated = merge(current, model, generated)
      if (updated != current) {
        IO.createDirectory(descriptor.getParentFile)
        IO.write(descriptor, updated)
        log.info(s"[sbt-cozy] synchronized ${generated.size} Web form descriptor entr${if (generated.size == 1) "y" else "ies"} from CML")
      }
    }
  }

  private def _parse(files: Seq[File]): Model = {
    val all = files.toVector.flatMap(file => IO.readLines(file).zipWithIndex.map { case (line, index) => (file, index + 1, line) })
    var top = ""
    var service: Option[String] = None
    var inoperations = false
    var currentoperation: Option[String] = None
    var currentoperationsettings = Map.empty[String, String]
    var currentoperationtype = ""
    var currentoperationinput: Option[String] = None
    var serviceform = false
    var defaultformaccess: Option[String] = None
    var defaultstayonerror: Option[String] = None
    var webconcerntarget: Option[String] = None
    var operations = Vector.empty[OperationForm]

    var inputname: Option[String] = None
    var inattributetable = false
    var currentattribute: Option[String] = None
    var attributes = Vector.empty[Attribute]
    var attributesettings = Map.empty[String, Map[String, String]]
    var inputs = Map.empty[String, InputModel]

    def _finish_operation_(): Unit = {
      for {
        svc <- service
        op <- currentoperation
      } {
        val selected =
          currentoperationsettings.get("form").exists(_.equalsIgnoreCase("true")) ||
            (serviceform && !currentoperationsettings.get("form").exists(_.equalsIgnoreCase("false")))
        if (selected)
          operations :+= OperationForm(svc, op, currentoperationtype, currentoperationinput, currentoperationsettings)
      }
      currentoperation = None
      currentoperationsettings = Map.empty
      currentoperationtype = ""
      currentoperationinput = None
    }

    def _finish_input_(): Unit = {
      inputname.foreach { name =>
        inputs += name -> InputModel(attributes.map { attr =>
          attr.copy(settings = attributesettings.getOrElse(attr.name, Map.empty))
        })
      }
      inputname = None
      attributes = Vector.empty
      attributesettings = Map.empty
      currentattribute = None
      inattributetable = false
    }

    all.foreach { case (_, _, raw) =>
      val line = raw.trim
      if (line.matches("#\\s+WEB\\s*")) {
        _finish_operation_()
        _finish_input_()
        top = "WEB"
        webconcerntarget = Some("top")
      } else if (line.startsWith("# ") && !line.matches("#\\s+WEB\\s*")) {
        _finish_operation_()
        _finish_input_()
        top = line.drop(1).trim
        service = None
        inoperations = false
        webconcerntarget = None
      } else if (top == "WEB") {
        _yaml_pair(line).foreach {
          case ("form.access", value) => defaultformaccess = Some(value)
          case ("form.stayOnError", value) => defaultstayonerror = Some(value)
          case ("access", value) => defaultformaccess = Some(value)
          case ("stayOnError", value) => defaultstayonerror = Some(value)
          case ("stay-on-error", value) => defaultstayonerror = Some(value)
          case _ =>
        }
      } else if (line.startsWith("## ") && top == "SERVICE") {
        _finish_operation_()
        _finish_input_()
        service = Some(line.drop(3).trim)
        serviceform = false
        inoperations = false
        webconcerntarget = None
      } else if (line.startsWith("## ") && top != "SERVICE") {
        _finish_operation_()
        _finish_input_()
        inputname = Some(line.drop(3).trim)
        webconcerntarget = None
      } else if (line.matches("###\\s+OPERATION\\s*")) {
        inoperations = true
        webconcerntarget = None
      } else if (line.matches("###\\s+Attribute\\s*")) {
        inattributetable = true
        currentattribute = None
        webconcerntarget = None
      } else if (line.startsWith("#### ") && top == "SERVICE" && inoperations) {
        _finish_operation_()
        currentoperation = Some(line.drop(5).trim)
        webconcerntarget = None
      } else if (line.startsWith("#### ") && inputname.nonEmpty) {
        currentattribute = Some(line.drop(5).trim)
        webconcerntarget = None
      } else if (line.matches("#####\\s+WEB\\s*")) {
        webconcerntarget =
          if (currentoperation.nonEmpty) Some("operation")
          else if (currentattribute.nonEmpty) Some("attribute")
          else if (service.nonEmpty) Some("service")
          else Some("top")
      } else if (line.startsWith("- ")) {
        _bullet_pair(line).foreach { case (key, value) =>
          val normalized = _normalize_key(key)
          if (normalized.startsWith("web.")) {
            val webkey = normalized.stripPrefix("web.")
            if (currentoperation.nonEmpty)
              currentoperationsettings += webkey -> value
            else if (currentattribute.nonEmpty)
              currentattribute.foreach { attr =>
                val current = attributesettings.getOrElse(attr, Map.empty)
                attributesettings += attr -> (current + (webkey -> value))
              }
            else if (service.nonEmpty && webkey == "form")
              serviceform = value.equalsIgnoreCase("true")
            else {
              webkey match {
                case "form.access" | "access" => defaultformaccess = Some(value)
                case "form.stayOnError" | "form.stay-on-error" | "stayOnError" | "stay-on-error" => defaultstayonerror = Some(value)
                case _ =>
              }
            }
          } else {
            webconcerntarget match {
              case Some("operation") => currentoperationsettings += normalized -> value
              case Some("attribute") => currentattribute.foreach { attr =>
                val current = attributesettings.getOrElse(attr, Map.empty)
                attributesettings += attr -> (current + (normalized -> value))
              }
              case Some("service") if normalized == "form" => serviceform = value.equalsIgnoreCase("true")
              case _ =>
                normalized match {
                  case "type" if currentoperation.nonEmpty => currentoperationtype = value
                  case "input" if currentoperation.nonEmpty => currentoperationinput = Some(value)
                  case _ =>
                }
            }
          }
        }
      } else if (inattributetable && line.startsWith("|") && line.endsWith("|") && !line.contains("---")) {
        val cells = line.stripPrefix("|").stripSuffix("|").split("\\|").toVector.map(_.trim)
        if (cells.size >= 3 && cells.head != "name")
          attributes :+= Attribute(cells(0), cells(1), cells(2), Map.empty)
      }
    }
    _finish_operation_()
    _finish_input_()
    Model(defaultformaccess, defaultstayonerror, operations, inputs)
  }

  def merge(
    current: String,
    model: Model,
    generated: Map[String, String]
  ): String = {
    val withoutgenerated = _remove_generated_blocks(current, generated.keySet)
    val base = if (withoutgenerated.trim.isEmpty) "form:\n" else withoutgenerated.stripSuffix("\n") + "\n"
    val withdefault = _sync_default(base, model)
    val withform = if (withdefault.linesIterator.exists(_.trim == "form:")) withdefault else withdefault + "form:\n"
    val generatedtext = generated.toVector.sortBy(_._1).map(_._2.stripSuffix("\n")).mkString("\n")
    _insert_form_entries(withform, generatedtext)
  }

  private def _insert_form_entries(current: String, entries: String): String = {
    val lines = current.stripSuffix("\n").linesIterator.toVector
    val formindex = lines.indexWhere(_ == "form:")
    if (formindex < 0) (current.stripSuffix("\n") + "\n" + entries).stripSuffix("\n") + "\n"
    else {
      val end = (formindex + 1 until lines.size).find { index =>
        val line = lines(index)
        line.trim.nonEmpty && !line.startsWith(" ")
      }.getOrElse(lines.size)
      (lines.take(end) ++ Vector(entries) ++ lines.drop(end)).mkString("\n").stripSuffix("\n") + "\n"
    }
  }

  private def _operation_block(componentname: String, op: OperationForm, model: Model): (String, String) = {
    val selector = op.selector(componentname)
    val controls = op.input.flatMap(model.inputs.get).toVector.flatMap(_.attributes)
    val stay = op.settings.get("stayOnError").orElse(op.settings.get("stay-on-error")).orElse(model.defaultstayonerror)
    val lines =
      Vector(s"  $selector:", "    # generated by sbt-cozy from CML WEB metadata") ++
        op.access(model.defaultformaccess).map(value => s"    access: ${_normalize_access(value)}").toVector ++
        op.settings.get("successRedirect").orElse(op.settings.get("success-redirect")).map(value => s"    successRedirect: $value").toVector ++
        stay.map(value => s"    stayOnError: $value").toVector ++
        (if (controls.nonEmpty)
          Vector("    controls:") ++ controls.flatMap { attr =>
            Vector(
              s"      ${attr.name}:",
              s"        type: ${attr.controlType}",
              s"        required: ${attr.settings.get("required").getOrElse(attr.required.toString)}"
            ) ++ attr.settings.get("readonly").map(value => s"        readonly: $value").toVector
          }
        else Vector.empty)
    selector -> (lines.mkString("\n") + "\n")
  }

  private def _remove_generated_blocks(current: String, selectors: Set[String]): String = {
    if (selectors.isEmpty)
      current
    else {
      val lines = current.linesIterator.toVector
      val out = scala.collection.mutable.ArrayBuffer.empty[String]
      var i = 0
      while (i < lines.size) {
        val trimmed = lines(i).trim
        if (lines(i).startsWith("  ") && !lines(i).startsWith("    ") && _form_block_selector(trimmed).exists(selectors.contains)) {
          i += 1
          while (i < lines.size && (lines(i).startsWith("    ") || lines(i).trim.isEmpty))
            i += 1
        } else {
          out += lines(i)
          i += 1
        }
      }
      out.mkString("\n")
    }
  }

  private def _sync_default(current: String, model: Model): String = {
    if (model.defaultformaccess.isEmpty && model.defaultstayonerror.isEmpty)
      current
    else {
      val lines = current.stripSuffix("\n").linesIterator.toVector
      val withoutdefault = _remove_default_block(lines).mkString("\n")
      val body = _default_block(model)
      if (withoutdefault.trim.isEmpty)
        body + "\n"
      else
        body + "\n" + withoutdefault.stripPrefix("\n").stripSuffix("\n") + "\n"
    }
  }

  private def _default_block(model: Model): String = {
    val lines = Vector("default:", "  form:") ++
      model.defaultformaccess.map(value => s"    access: ${_normalize_access(value)}").toVector ++
      model.defaultstayonerror.map(value => s"    stayOnError: $value").toVector
    lines.mkString("\n")
  }

  private def _remove_default_block(lines: Vector[String]): Vector[String] = {
    val start = lines.indexWhere(_.trim == "default:")
    if (start < 0)
      lines
    else {
      val end = (start + 1 until lines.size).find { i =>
        val line = lines(i)
        line.nonEmpty && !line.startsWith(" ") && !line.startsWith("\t")
      }.getOrElse(lines.size)
      lines.take(start) ++ lines.drop(end)
    }
  }

  private def _form_block_selector(trimmed: String): Option[String] = {
    val i = trimmed.indexOf(':')
    if (i > 0)
      Some(trimmed.take(i))
    else
      None
  }

  private def _form_block_selectors(text: String): Set[String] =
    text.linesIterator.collect {
      case line if line.startsWith("  ") && !line.startsWith("    ") =>
        _form_block_selector(line.trim)
    }.flatten.toSet

  private def _bullet_pair(line: String): Option[(String, String)] = {
    val body = line.stripPrefix("- ").trim
    val i = body.indexOf("::")
    if (i >= 0) Some(body.take(i).trim -> body.drop(i + 2).trim) else None
  }

  private def _yaml_pair(line: String): Option[(String, String)] = {
    val i = line.indexOf(':')
    if (i >= 0) {
      val key = line.take(i).trim
      val value = line.drop(i + 1).trim
      if (key.nonEmpty && value.nonEmpty) Some(key -> value) else None
    } else None
  }

  private def _normalize_key(value: String): String =
    value.trim.replace("_", "-")

  private def _normalize_segment(value: String): String = {
    val s = value.trim
    s.zipWithIndex.flatMap { case (c, i) =>
      if (c.isUpper && i > 0) Vector('-', c.toLower)
      else Vector(c.toLower)
    }.mkString.replace("_", "-")
  }

  private def _normalize_access(value: String): String =
    value.trim.toLowerCase(java.util.Locale.ROOT) match {
      case "public" => "anonymous"
      case "protected" => "authenticated"
      case x => x
    }
}

private[cozy] object CozyGenerationState {
  private val _state_version = "3"
  private val _input_prefix = "input."
  private val _setting_prefix = "setting."

  final case class Inputs(
    backend: String,
    packagePrefix: String,
    generateDerivedAggregates: Boolean,
    generateDerivedViews: Boolean,
    settings: Vector[(String, String)],
    files: Vector[(String, Long)]
  )

  def capture(sourcedir: File, cozyfiles: Seq[File], backend: String, config: CozyConfig, settings: Map[String, String] = Map.empty): Inputs = {
    val files = cozyfiles.map { path =>
      CozyPackaging.relativepath(sourcedir, path).replace('\\', '/') -> path.lastModified()
    }.toVector.sortBy(_._1)
    Inputs(
      backend = backend,
      packagePrefix = config.packagePrefix.getOrElse(""),
      generateDerivedAggregates = config.generateDerivedAggregates,
      generateDerivedViews = config.generateDerivedViews,
      settings = settings.toVector.sortBy(_._1),
      files = files
    )
  }

  def currentoutputs(targetdir: File): Seq[File] = {
    val legacygenerated = CozyGenerator.generatedFiles(targetdir)
    val delegatedgenerated = CozyDelegatedGenerator.generatedFiles(targetdir)
    (legacygenerated ++ delegatedgenerated)
      .groupBy(_.getAbsolutePath)
      .values
      .map(_.head)
      .toVector
      .sortBy(_.getAbsolutePath)
  }

  def isUpToDate(statefile: File, currentinputs: Inputs, currentoutputs: Seq[File]): Boolean = {
    _read(statefile).contains(currentinputs) &&
    currentoutputs.nonEmpty &&
    currentoutputs.forall(_.isFile)
  }

  def write(statefile: File, inputs: Inputs): Unit = {
    val properties = new java.util.Properties()
    properties.setProperty("version", _state_version)
    properties.setProperty("backend", inputs.backend)
    properties.setProperty("packagePrefix", inputs.packagePrefix)
    properties.setProperty("generateDerivedAggregates", inputs.generateDerivedAggregates.toString)
    properties.setProperty("generateDerivedViews", inputs.generateDerivedViews.toString)
    properties.setProperty("setting.count", inputs.settings.size.toString)
    inputs.settings.zipWithIndex.foreach {
      case ((key, value), index) =>
        properties.setProperty(s"${_setting_prefix}${index}.key", key)
        properties.setProperty(s"${_setting_prefix}${index}.value", value)
    }
    properties.setProperty("input.count", inputs.files.size.toString)
    inputs.files.zipWithIndex.foreach {
      case ((path, timestamp), index) =>
        properties.setProperty(s"${_input_prefix}${index}.path", path)
        properties.setProperty(s"${_input_prefix}${index}.timestamp", timestamp.toString)
    }

    IO.createDirectory(statefile.getParentFile)
    val out = new java.io.FileOutputStream(statefile)
    try properties.store(out, "Generated by sbt-cozy")
    finally out.close()
  }

  private def _read(statefile: File): Option[Inputs] = {
    if (!statefile.isFile) {
      None
    } else {
      val properties = new java.util.Properties()
      val in = new java.io.FileInputStream(statefile)
      try properties.load(in)
      finally in.close()

      if (properties.getProperty("version") != _state_version) {
        None
      } else {
        val settingcount = Option(properties.getProperty("setting.count")).flatMap(_parse_int).getOrElse(0)
        val settings = Vector.tabulate(settingcount) { index =>
          val key = properties.getProperty(s"${_setting_prefix}${index}.key")
          val value = properties.getProperty(s"${_setting_prefix}${index}.value")
          key -> value
        }
        val inputcount = Option(properties.getProperty("input.count")).flatMap(_parse_int).getOrElse(0)
        val files = Vector.tabulate(inputcount) { index =>
          val path = properties.getProperty(s"${_input_prefix}${index}.path")
          val timestamp = properties.getProperty(s"${_input_prefix}${index}.timestamp")
          path -> timestamp.toLong
        }
        Some(
          Inputs(
            backend = properties.getProperty("backend", ""),
            packagePrefix = properties.getProperty("packagePrefix", ""),
            generateDerivedAggregates = properties.getProperty("generateDerivedAggregates", "true").toBoolean,
            generateDerivedViews = properties.getProperty("generateDerivedViews", "true").toBoolean,
            settings = settings,
            files = files
          )
        )
      }
    }
  }

  private def _parse_int(value: String): Option[Int] =
    try Some(value.toInt)
    catch {
      case _: NumberFormatException => None
    }
}

private[cozy] final case class SourceLocation(file: File, line: Int) {
  def render: String = s"${file.getPath}:${line}"
}

private[cozy] sealed trait CozyDefinition {
  def name: String
  def location: SourceLocation
}

private[cozy] final case class EntityDef(name: String, location: SourceLocation) extends CozyDefinition
private[cozy] final case class AggregateDef(name: String, location: SourceLocation) extends CozyDefinition
private[cozy] final case class ViewDef(name: String, location: SourceLocation) extends CozyDefinition
private[cozy] final case class CommandDef(name: String, location: SourceLocation) extends CozyDefinition
private[cozy] final case class QueryDef(name: String, location: SourceLocation) extends CozyDefinition
private[cozy] final case class EventDef(name: String, location: SourceLocation) extends CozyDefinition
private[cozy] final case class OperationDef(
  name: String,
  linkedKind: Option[String],
  linkedName: Option[String],
  location: SourceLocation
) extends CozyDefinition

private[cozy] final case class CozyModel(
  packageName: String,
  entities: Vector[EntityDef],
  aggregates: Vector[AggregateDef],
  views: Vector[ViewDef],
  commands: Vector[CommandDef],
  queries: Vector[QueryDef],
  events: Vector[EventDef],
  operations: Vector[OperationDef]
)

private[cozy] final case class CozyError(location: SourceLocation, message: String) {
  def render: String = s"[sbt-cozy] ${location.render}: ${message}"
}

private[cozy] object CozyParser {
  private val _default_package_name = "cozy.generated"

  private sealed trait Statement {
    def location: SourceLocation
  }

  private final case class PackageStmt(name: String, location: SourceLocation) extends Statement
  private final case class EntityStmt(name: String, location: SourceLocation) extends Statement
  private final case class AggregateStmt(name: String, location: SourceLocation) extends Statement
  private final case class ViewStmt(name: String, location: SourceLocation) extends Statement
  private final case class CommandStmt(name: String, location: SourceLocation) extends Statement
  private final case class QueryStmt(name: String, location: SourceLocation) extends Statement
  private final case class EventStmt(name: String, location: SourceLocation) extends Statement
  private final case class OperationStmt(
    name: String,
    kind: Option[String],
    target: Option[String],
    location: SourceLocation
  ) extends Statement

  def parseAll(files: Seq[File]): Either[CozyError, CozyModel] = {
    var packagedecls = Vector.empty[PackageStmt]
    var entities = Vector.empty[EntityDef]
    var aggregates = Vector.empty[AggregateDef]
    var views = Vector.empty[ViewDef]
    var commands = Vector.empty[CommandDef]
    var queries = Vector.empty[QueryDef]
    var events = Vector.empty[EventDef]
    var operations = Vector.empty[OperationDef]

    files.foreach { file =>
      val lines = IO.readLines(file)
      lines.zipWithIndex.foreach {
        case (rawline, idx) =>
          val location = SourceLocation(file, idx + 1)
          _parse_line(rawline, location) match {
            case Right(None) =>
            case Right(Some(stmt)) =>
              stmt match {
                case s: PackageStmt => packagedecls :+= s
                case s: EntityStmt => entities :+= EntityDef(s.name, s.location)
                case s: AggregateStmt => aggregates :+= AggregateDef(s.name, s.location)
                case s: ViewStmt => views :+= ViewDef(s.name, s.location)
                case s: CommandStmt => commands :+= CommandDef(s.name, s.location)
                case s: QueryStmt => queries :+= QueryDef(s.name, s.location)
                case s: EventStmt => events :+= EventDef(s.name, s.location)
                case s: OperationStmt =>
                  operations :+= OperationDef(s.name, s.kind, s.target, s.location)
              }
            case Left(error) => return Left(error)
          }
      }
    }

    val packagename = packagedecls.map(_.name).distinct match {
      case Vector() => _default_package_name
      case Vector(single) => single
      case many =>
        val detail = many.mkString(", ")
        return Left(CozyError(packagedecls.head.location, s"multiple package declarations found: ${detail}"))
    }

    Right(
      CozyModel(
        packageName = packagename,
        entities = entities,
        aggregates = aggregates,
        views = views,
        commands = commands,
        queries = queries,
        events = events,
        operations = operations
      )
    )
  }

  private def _parse_line(raw: String, location: SourceLocation): Either[CozyError, Option[Statement]] = {
    val line = raw.trim
    if (line.isEmpty || line.startsWith("#") || line.startsWith("//")) {
      Right(None)
    } else {
      val tokens = line.split("\\s+").toList
      tokens match {
        case "package" :: pkg :: Nil =>
          _parse_package_name(pkg, location).map(name => Some(PackageStmt(name, location)))

        case "entity" :: name :: Nil =>
          _parse_identifier(name, location).map(n => Some(EntityStmt(n, location)))

        case "aggregate" :: name :: Nil =>
          _parse_identifier(name, location).map(n => Some(AggregateStmt(n, location)))

        case "view" :: name :: Nil =>
          _parse_identifier(name, location).map(n => Some(ViewStmt(n, location)))

        case "command" :: name :: Nil =>
          _parse_identifier(name, location).map(n => Some(CommandStmt(n, location)))

        case "query" :: name :: Nil =>
          _parse_identifier(name, location).map(n => Some(QueryStmt(n, location)))

        case "event" :: name :: Nil =>
          _parse_identifier(name, location).map(n => Some(EventStmt(n, location)))

        case "operation" :: opname :: Nil =>
          _parse_identifier(opname, location).map(n => Some(OperationStmt(n, None, None, location)))

        case "operation" :: opname :: kind :: target :: Nil =>
          _parse_operation(opname, kind, target, location).map(Some(_))

        case "operation" :: opname :: "uses" :: kind :: target :: Nil =>
          _parse_operation(opname, kind, target, location).map(Some(_))

        case _ =>
          Left(
            CozyError(
              location,
              s"unrecognized syntax '${line}'. expected: package/entity/aggregate/view/command/query/event/operation"
            )
          )
      }
    }
  }

  private def _parse_operation(
    opname: String,
    kind: String,
    target: String,
    location: SourceLocation
  ): Either[CozyError, OperationStmt] = {
    for {
      parsedname <- _parse_identifier(opname, location)
      parsedtarget <- _parse_identifier(target, location)
      parsedkind <- kind match {
        case "command" | "query" => Right(kind)
        case other => Left(CozyError(location, s"operation link kind must be command or query, but was '${other}'"))
      }
    } yield OperationStmt(parsedname, Some(parsedkind), Some(parsedtarget), location)
  }

  private def _parse_package_name(name: String, location: SourceLocation): Either[CozyError, String] = {
    val SEGMENT_PATTERN = "^[A-Za-z_][A-Za-z0-9_]*$".r
    val valid = name.nonEmpty && name.split("\\.", -1).toVector.forall(segment => SEGMENT_PATTERN.pattern.matcher(segment).matches())
    if (valid) {
      Right(name)
    } else {
      Left(CozyError(location, s"invalid package name '${name}'"))
    }
  }

  private def _parse_identifier(name: String, location: SourceLocation): Either[CozyError, String] = {
    val NAME_PATTERN = "[A-Za-z_][A-Za-z0-9_]*".r
    if (NAME_PATTERN.pattern.matcher(name).matches()) {
      Right(name)
    } else {
      Left(CozyError(location, s"invalid identifier '${name}'"))
    }
  }
}

private[cozy] object CozyModelValidator {
  def validate(model: CozyModel): Either[CozyError, Unit] = {
    val duplicatecheck =
      _check_duplicates("entity", model.entities)
        .orElse(_check_duplicates("aggregate", model.aggregates))
        .orElse(_check_duplicates("view", model.views))
        .orElse(_check_duplicates("command", model.commands))
        .orElse(_check_duplicates("query", model.queries))
        .orElse(_check_duplicates("event", model.events))
        .orElse(_check_duplicates("operation", model.operations))

    duplicatecheck match {
      case Some(error) => Left(error)
      case None => _validate_operation_links(model)
    }
  }

  private def _check_duplicates(kind: String, definitions: Seq[CozyDefinition]): Option[CozyError] = {
    definitions
      .groupBy(_.name)
      .collectFirst {
        case (name, occurrences) if occurrences.size > 1 =>
          CozyError(occurrences.head.location, s"duplicate ${kind} definition '${name}'")
      }
  }

  private def _validate_operation_links(model: CozyModel): Either[CozyError, Unit] = {
    val commands = model.commands.iterator.map(_.name).toSet
    val queries = model.queries.iterator.map(_.name).toSet

    model.operations.collectFirst {
      case op if op.linkedKind.contains("command") && op.linkedName.exists(name => !commands.contains(name)) =>
        CozyError(op.location, s"operation '${op.name}' references unknown command '${op.linkedName.get}'")
      case op if op.linkedKind.contains("query") && op.linkedName.exists(name => !queries.contains(name)) =>
        CozyError(op.location, s"operation '${op.name}' references unknown query '${op.linkedName.get}'")
    } match {
      case Some(error) => Left(error)
      case None => Right(())
    }
  }
}

private[cozy] object CozyGenerator {
  private val _ownership_marker = "Generated by sbt-cozy"
  private val _sections = Seq("entity", "aggregate", "view", "command", "query", "operation")

  def generatedFiles(targetdir: File): Seq[File] =
    _sections.flatMap(section => ((targetdir / section) ** "*.scala").get)
      .filter(_is_owned)
      .sortBy(_.getAbsolutePath)

  def generate(model: CozyModel, targetdir: File, config: CozyConfig): Seq[File] = {
    val basepackage = config.applyPackagePrefix(model.packageName)

    val entityfiles = model.entities.sortBy(_.name).map { entity =>
      _render_class(
        targetdir = targetdir,
        section = "entity",
        filename = s"${entity.name}.scala",
        packagename = basepackage,
        body = s"final case class ${entity.name}(id: String)"
      )
    }

    val aggregatenames = if (config.generateDerivedAggregates) {
      val explicit = model.aggregates.map(_.name)
      val derived = model.entities.map(entity => s"${entity.name}Aggregate")
      (explicit ++ derived).distinct.sorted
    } else {
      model.aggregates.map(_.name).distinct.sorted
    }

    val aggregatefiles = aggregatenames.map { name =>
      _render_class(
        targetdir = targetdir,
        section = "aggregate",
        filename = s"${name}.scala",
        packagename = basepackage,
        body = s"final case class ${name}(id: String)"
      )
    }

    val viewnames = if (config.generateDerivedViews) {
      val explicit = model.views.map(_.name)
      val derived = model.entities.map(entity => s"${entity.name}View")
      (explicit ++ derived).distinct.sorted
    } else {
      model.views.map(_.name).distinct.sorted
    }

    val viewfiles = viewnames.map { name =>
      _render_class(
        targetdir = targetdir,
        section = "view",
        filename = s"${name}.scala",
        packagename = basepackage,
        body = s"final case class ${name}(id: String)"
      )
    }

    val commandfiles = model.commands.sortBy(_.name).map { command =>
      _render_class(
        targetdir = targetdir,
        section = "command",
        filename = s"${command.name}.scala",
        packagename = basepackage,
        body = s"final case class ${command.name}(payload: String)"
      )
    }

    val queryfiles = model.queries.sortBy(_.name).map { query =>
      _render_class(
        targetdir = targetdir,
        section = "query",
        filename = s"${query.name}.scala",
        packagename = basepackage,
        body = s"final case class ${query.name}(criteria: String)"
      )
    }

    val operationfiles = model.operations.sortBy(_.name).map { operation =>
      val body =
        s"""final case class ${operation.name}(input: String)
object ${operation.name} {
  val linkedKind: Option[String] = ${_format_option(operation.linkedKind)}
  val linkedName: Option[String] = ${_format_option(operation.linkedName)}
}"""

      _render_class(
        targetdir = targetdir,
        section = "operation",
        filename = s"${operation.name}.scala",
        packagename = basepackage,
        body = body
      )
    }

    val generated = (entityfiles ++ aggregatefiles ++ viewfiles ++ commandfiles ++ queryfiles ++ operationfiles).toVector

    _delete_owned_files(targetdir)
    generated.foreach {
      case (path, content) =>
        IO.createDirectory(path.getParentFile)
        IO.write(path, content)
    }

    generated.map(_._1)
  }

  private def _render_class(
    targetdir: File,
    section: String,
    filename: String,
    packagename: String,
    body: String
  ): (File, String) = {
    val output = targetdir / section / filename
    val content =
      s"""// ${_ownership_marker}. DO NOT EDIT.
package ${packagename}.${section}

${body}
"""

    (output, content)
  }

  private def _delete_owned_files(targetdir: File): Unit = {
    IO.delete(generatedFiles(targetdir))
  }

  private def _is_owned(path: File): Boolean = {
    path.exists() && path.isFile && IO.readLines(path).headOption.exists(_.contains(_ownership_marker))
  }

  private def _format_option(value: Option[String]): String = value match {
    case Some(v) => s"""Some("${v}")"""
    case None => "None"
  }
}

private[cozy] object CozyCarAbiEvidence {
  private val _abi_identity = "target/cozy/abi-manifest.json"

  def abiFile(targetBase: File): File =
    targetBase / "cozy" / "abi-manifest.json"

  def runtimeManifest(targetBase: File): File =
    targetBase / "cncf.d" / "car-runtime-manifest.json"

  def isDeclared(targetBase: File): Boolean =
    _declared_paths(runtimeManifest(targetBase)).contains(_abi_identity)

  def requireGenerated(targetBase: File, manifest: File): File = {
    val abi = abiFile(targetBase)
    if (_declared_paths(manifest).count(_ == _abi_identity) != 1 || !abi.isFile || abi.length() == 0L)
      sys.error(s"[sbt-cozy] development runtime evidence requires one current generated CML ABI: ${abi.getAbsolutePath}")
    abi
  }

  def invalidate(targetBase: File): Unit = {
    invalidateRuntimeManifest(targetBase)
    Files.deleteIfExists(abiFile(targetBase).toPath)
  }

  def invalidateRuntimeManifest(targetBase: File): Unit = {
    Files.deleteIfExists(runtimeManifest(targetBase).toPath)
  }

  private def _declared_paths(manifest: File): Vector[String] =
    if (!manifest.isFile) Vector.empty
    else _root_.io.circe.parser.parse(IO.read(manifest)).toOption
      .flatMap(_.hcursor.get[Vector[_root_.io.circe.Json]]("evidence").toOption)
      .toVector.flatten.flatMap(_.hcursor.get[String]("path").toOption)
}

private[cozy] object CozyDelegatedGenerator {
  private val _manifest_relative_path = "sbt-cozy/generated-files.txt"
  private val _source_marker = "/src_managed/main/"
  private val _legacy_source_marker = "/src_managed/main/scala/"

  def generatedFiles(targetdir: File): Seq[File] =
    (targetdir ** "*.scala").get.filter(_.isFile).sortBy(_.getAbsolutePath)

  def generateSelected(input: CozyDevelopmentArtifactOverlay.Input,
    resolved: CozyDevelopmentArtifactOverlay.GeneratorResolution, sourcedir: File, cozyfiles: Seq[File],
    targetdir: File, targetbasedir: File, basedir: File, settings: Map[String, String], log: Logger): Seq[File] = {
    val workdir = targetbasedir / "sbt-cozy" / "development-generation" / input.selection
    val resultdir = targetbasedir / "sbt-cozy" / "development-results" / input.selection
    val manifestfile = targetbasedir / _manifest_relative_path
    CozyDevelopmentArtifactOverlay.validateGenerationPaths(input, Seq(workdir, resultdir, targetdir, manifestfile))
    _cleanup_previous_generated_files(manifestfile)
    IO.delete(workdir)
    IO.delete(resultdir)
    IO.createDirectory(workdir)
    IO.createDirectory(resultdir)
    IO.createDirectory(targetdir)
    val results = cozyfiles.zipWithIndex.map { case (source, index) =>
      val output = workdir / s"run-$index"
      val result = resultdir / s"run-$index.json"
      val files = CozyDevelopmentArtifactOverlay.runGenerator(input, resolved, sourcedir, source, output, result, settings, log)
      val generated = files.filter(file => file.getName.endsWith(".scala") &&
        file.getAbsolutePath.replace('\\', '/').contains(_source_marker)).map { file =>
        val relative = _relative_from_generated_root(file, _source_marker).getOrElse(file.getName)
        installGeneratedSource(file, targetdir, relative, _relative_from_generated_root(file, _legacy_source_marker))
      }
      result -> generated
    }
    val generated = results.flatMap(_._2).groupBy(_.getAbsolutePath).values.map(_.last).toVector.sortBy(_.getAbsolutePath)
    if (generated.isEmpty) sys.error("[sbt-cozy] selected generator returned no managed Scala sources")
    installComponentApiDescriptor(workdir, targetbasedir)
    installModelMetadata(workdir, targetbasedir)
    CozyRuntimeAbiResources.install(workdir, targetbasedir)
    val java = new File(new File(System.getProperty("java.home"), "bin"), "java")
    val command = Vector(java.getAbsolutePath, "-cp", resolved.classpath.map(_.getAbsolutePath).mkString(_root_.java.io.File.pathSeparator), "cozy.Cozy")
    installGenerationProvenance(workdir, targetbasedir, basedir, None, command, log)
    _write_generated_manifest(manifestfile, generated)
    CozyDevelopmentArtifactOverlay.recordGeneration(input, results.map(_._1), generated)
    generated
  }

  def generate(
    sourcedir: File,
    cozyfiles: Seq[File],
    targetdir: File,
    targetbasedir: File,
    basedir: File,
    delegateprojectdir: Option[File],
    delegatecommand: Seq[String],
    settings: Map[String, String],
    log: Logger
  ): Seq[File] = {
    val workdir = targetbasedir / "sbt-cozy" / "delegate-work"
    val manifestfile = targetbasedir / _manifest_relative_path

    _cleanup_previous_generated_files(manifestfile)
    IO.delete(workdir)
    IO.createDirectory(workdir)
    IO.createDirectory(targetdir)

    val generated = cozyfiles.zipWithIndex.flatMap {
      case (source, index) =>
        _generate_from_one_source(
          source = source,
          runindex = index,
          targetdir = targetdir,
          workdir = workdir,
          basedir = basedir,
          delegateprojectdir = delegateprojectdir,
          delegatecommand = delegatecommand,
          settings = settings,
          log = log
        )
    }

    val uniquegenerated = generated
      .groupBy(_.getAbsolutePath)
      .values
      .map(_.last)
      .toVector
      .sortBy(_.getAbsolutePath)

    installComponentApiDescriptor(workdir, targetbasedir)
    installModelMetadata(workdir, targetbasedir)
    CozyRuntimeAbiResources.install(workdir, targetbasedir)
    installGenerationProvenance(
      workdir = workdir,
      targetbasedir = targetbasedir,
      basedir = basedir,
      delegateprojectdir = delegateprojectdir,
      delegatecommand = delegatecommand,
      log = log
    )
    IO.delete(workdir)

    _write_generated_manifest(manifestfile, uniquegenerated)

    if (uniquegenerated.isEmpty) {
      sys.error(s"[sbt-cozy] cozy backend produced no Scala sources from ${sourcedir.getAbsolutePath}")
    }

    log.info(s"[sbt-cozy] generated ${uniquegenerated.size} Scala source(s) using cozy backend")
    uniquegenerated
  }

  private[cozy] def installComponentApiDescriptor(workdir: File, targetbasedir: File): Unit = {
    val descriptors = (workdir ** "component-api-descriptor.json").get.filter(_.isFile).sortBy(_.getAbsolutePath)
    descriptors match {
      case Seq() =>
        val targetdescriptor = targetbasedir / "cozy" / "component-api-descriptor.json"
        if (targetdescriptor.isFile)
          IO.delete(targetdescriptor)
      case Seq(descriptor) =>
        val targetdescriptor = targetbasedir / "cozy" / "component-api-descriptor.json"
        IO.createDirectory(targetdescriptor.getParentFile)
        IO.copyFile(descriptor, targetdescriptor, preserveLastModified = true)
      case _ =>
        sys.error(s"[sbt-cozy] multiple component API descriptors were generated: ${descriptors.map(_.getAbsolutePath).mkString(", ")}")
    }
  }

  private[cozy] def installModelMetadata(workdir: File, targetbasedir: File): Unit = {
    val metadata = (workdir ** "model-metadata.json").get.filter(_.isFile).sortBy(_.getAbsolutePath)
    val targetmetadata = targetbasedir / "cozy" / "model-metadata.json"
    val targetmetadatadir = targetbasedir / "cozy" / "model-metadata"
    clearModelMetadata(targetbasedir)
    metadata match {
      case Seq() =>
      case Seq(source) =>
        IO.createDirectory(targetmetadata.getParentFile)
        IO.copyFile(source, targetmetadata, preserveLastModified = true)
      case sources =>
        IO.createDirectory(targetmetadatadir)
        sources.zipWithIndex.foreach { case (source, index) =>
          IO.copyFile(source, targetmetadatadir / f"model-${index + 1}%03d.json", preserveLastModified = true)
        }
    }
  }

  def modelMetadataFiles(targetBase: File): Vector[File] = {
    val targetmetadata = targetBase / "cozy" / "model-metadata.json"
    val targetmetadatadir = targetBase / "cozy" / "model-metadata"
    Option(targetmetadata).filter(_.isFile).toVector ++
      (targetmetadatadir ** "*.json").get.filter(_.isFile).sortBy(_.getAbsolutePath)
  }

  def clearModelMetadata(targetBase: File): Unit = {
    Files.deleteIfExists((targetBase / "cozy" / "model-metadata.json").toPath)
    IO.delete(targetBase / "cozy" / "model-metadata")
  }

  def invalidateCarModel(targetBase: File): Unit = {
    CozyCarAbiEvidence.invalidate(targetBase)
    clearModelMetadata(targetBase)
  }

  private[cozy] def hasModelMetadata(targetbasedir: File, expectedcount: Int): Boolean =
    modelMetadataFiles(targetbasedir).size == expectedcount

  private[cozy] def installGenerationProvenance(
    workdir: File,
    targetbasedir: File,
    basedir: File,
    delegateprojectdir: Option[File],
    delegatecommand: Seq[String],
    log: Logger
  ): Unit = {
    val provenance = (workdir ** "generation-provenance.json").get.
      filter(_.isFile).
      filter(_.getAbsolutePath.replace('\\', '/').endsWith("/target/cozy/generation-provenance.json")).
      sortBy(_.getAbsolutePath)
    val targetprovenance = targetbasedir / "cozy" / "generation-provenance.json"
    provenance match {
      case Seq() =>
        if (targetprovenance.isFile)
          IO.delete(targetprovenance)
      case Seq(source) =>
        val delegatedroot = source.getParentFile.getParentFile.getParentFile
        CozySbtBridge.rebindGenerationProvenance(
          delegatedProvenance = source,
          delegatedOutputRoot = delegatedroot,
          projectRoot = basedir,
          baseDirectory = basedir,
          delegateProjectDirectory = delegateprojectdir,
          delegateCommand = delegatecommand,
          log = log
        )
      case sources =>
        val delegatedinputs = sources.map { source =>
          val delegatedroot = source.getParentFile.getParentFile.getParentFile
          source -> delegatedroot
        }
        CozySbtBridge.aggregateRebindGenerationProvenance(
          delegatedInputs = delegatedinputs,
          projectRoot = basedir,
          baseDirectory = basedir,
          delegateProjectDirectory = delegateprojectdir,
          delegateCommand = delegatecommand,
          log = log
        )
    }
  }

  private[cozy] def hasGenerationProvenance(targetbasedir: File): Boolean =
    (targetbasedir / "cozy" / "generation-provenance.json").isFile

  private def _generate_from_one_source(
    source: File,
    runindex: Int,
    targetdir: File,
    workdir: File,
    basedir: File,
    delegateprojectdir: Option[File],
    delegatecommand: Seq[String],
    settings: Map[String, String],
    log: Logger
  ): Seq[File] = {
    val savedir = workdir / s"run-${runindex}"
    IO.createDirectory(savedir)
    val delegate = CozySbtBridge.resolveGenerate(
      basedir = basedir,
      explicitProjectDir = delegateprojectdir,
      delegatecommand = delegatecommand,
      source = source,
      savedir = savedir,
      settings = settings
    )
    val command = delegate.command

    log.info(s"[sbt-cozy] delegate to cozy: ${source.getAbsolutePath}")
    val outlines = scala.collection.mutable.ArrayBuffer.empty[String]
    val errlines = scala.collection.mutable.ArrayBuffer.empty[String]
    val exit = Process(command, delegate.cwd).!(ProcessLogger(
      out => {
        outlines += out
        log.debug(s"[sbt-cozy/cozy] $out")
      },
      err => {
        errlines += err
        log.warn(s"[sbt-cozy/cozy] $err")
      }
    ))
    if (exit != 0) {
      val details = (outlines ++ errlines).takeRight(40).mkString("\n")
      sys.error(delegateFailureMessage(
        source,
        command,
        delegate.cwd,
        exit,
        details,
        settings
      ))
    }

    val generatedsources = (savedir ** "*.scala").get
      .filter(_.isFile)
      .filter(path => path.getAbsolutePath.replace('\\', '/').contains(_source_marker))
      .sortBy(_.getAbsolutePath)

    generatedsources.map { generated =>
      val relative = _relative_from_generated_root(generated, _source_marker).getOrElse(generated.getName)
      installGeneratedSource(generated, targetdir, relative,
        _relative_from_generated_root(generated, _legacy_source_marker))
    }
  }

  private[cozy] def generatedDestination(targetDir: File, relative: String): File = {
    val normalized = _normalize_path(relative)
    // The configured managed root may already include the legacy Scala root.
    // Preserve canonical main-root layout otherwise (including library output).
    val path = if (targetDir.getName == "scala") normalized.stripPrefix("scala/") else normalized
    targetDir / _normalize_path(path)
  }

  private[cozy] def installGeneratedSource(generated: File, targetDir: File,
    relative: String, legacyRelative: Option[String]
  ): File = {
    if (Files.isSymbolicLink(generated.toPath) || !generated.isFile)
      sys.error(s"[sbt-cozy] generated source is missing, unsafe, or not a regular file: $generated")
    val destination = generatedDestination(targetDir, relative)
    val obsolete = (Vector(targetDir / _normalize_path(relative)) ++
      legacyRelative.map(path => targetDir / _normalize_path(path)).toVector).
      distinct.filter(_ != destination)
    obsolete.foreach { file =>
      _require_generated_path(targetDir, file)
      Files.deleteIfExists(file.toPath)
    }
    _require_generated_path(targetDir, destination)
    IO.createDirectory(destination.getParentFile)
    Files.copy(generated.toPath, destination.toPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    destination
  }

  private def _require_generated_path(root: File, selected: File): Unit = {
    val base = root.toPath.toAbsolutePath.normalize()
    val path = selected.toPath.toAbsolutePath.normalize()
    if (path == base || !path.startsWith(base))
      sys.error(s"[sbt-cozy] generated source is outside the selected managed root: $path")
    val segments = base.relativize(path).iterator().asScala.toVector
    val parents = segments.dropRight(1).scanLeft(base)((parent, segment) => parent.resolve(segment))
    parents.foreach { parent =>
      if (Files.isSymbolicLink(parent) ||
          (Files.exists(parent, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(parent)))
        sys.error(s"[sbt-cozy] generated source parent is unsafe or not a directory: $parent")
    }
    if (Files.isSymbolicLink(path) ||
        (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path)))
      sys.error(s"[sbt-cozy] generated source destination is unsafe or not a regular file: $path")
  }

  private[cozy] def delegateFailureMessage(
    source: File,
    command: Seq[String],
    cwd: File,
    exitCode: Int,
    details: String,
    settings: Map[String, String]
  ): String = {
    val generator =
      settings.get(CozyGenerationVersionContract.COZY_VERSION_KEY).
        map(version => s"org.simplemodeling:cozy_2.12:$version").
        getOrElse("missing")
    s"""[sbt-cozy] cozy delegate failed ($exitCode) for ${source.getAbsolutePath}
       |[sbt-cozy] generator: $generator
       |[sbt-cozy] command: ${command.mkString(" ")}
       |[sbt-cozy] cwd: ${cwd.getAbsolutePath}
       |[sbt-cozy] recovery: publish-or-select-the-exact-project-owned-Cozy-generator-coordinate
       |[sbt-cozy] recent logs:
       |$details""".stripMargin
  }

  private def _cleanup_previous_generated_files(manifestfile: File): Unit = {
    if (manifestfile.isFile) {
      IO.readLines(manifestfile)
        .map(_.trim)
        .filter(_.nonEmpty)
        .map(file)
        .foreach { path =>
          if (path.exists()) {
            IO.delete(path)
          }
        }
      IO.delete(manifestfile)
    }
  }

  private def _write_generated_manifest(manifestfile: File, generated: Seq[File]): Unit = {
    IO.createDirectory(manifestfile.getParentFile)
    val content = generated.map(_.getAbsolutePath).mkString("", "\n", "\n")
    IO.write(manifestfile, content)
  }

  private def _relative_from_generated_root(file: File, marker: String): Option[String] = {
    val absolute = file.getAbsolutePath
    val normalized = absolute.replace('\\', '/')
    val index = normalized.indexOf(marker)
    if (index < 0) {
      None
    } else {
      Some(normalized.substring(index + marker.length))
    }
  }

  private def _normalize_path(path: String): String = {
    val normalized = path.replace('\\', '/')
    if (normalized.isEmpty || normalized.startsWith("/") ||
        normalized.matches("^[A-Za-z]:.*") ||
        normalized.split("/", -1).exists(segment => segment.isEmpty || segment == "." || segment == ".."))
      sys.error(s"[sbt-cozy] generated source path must be a safe relative path: $path")
    normalized
  }
}

final case class CozyPackageMetadata(
  component: String,
  extensions: Map[String, String],
  config: Map[String, String]
)

private[cozy] object CozyManifestMetadata {
  private val _component_key = "component"
  private val _componentlets_key = "componentlets"
  private val _componentlet_prefix = "componentlet."
  private val _descriptor_json_key = "componentDescriptorJson"

  def from(
    metadata: Map[String, String],
    defaultcomponent: String,
    version: String,
    hascmlstylesnapshot: Boolean = false
  ): CozyPackageMetadata = {
    val component = metadata.getOrElse(_component_key, defaultcomponent)
    val canonicalcomponent =
      metadata.get("namespace").exists(_.nonEmpty) &&
        metadata.get("id").exists(_.nonEmpty) &&
        metadata.get("qualifiedIdentity").contains(component)
    val componentletnames = _componentlet_names(metadata)
    val reservedkeys = Set(_component_key, _componentlets_key, _descriptor_json_key) ++
      metadata.keySet.filter(_.startsWith(_componentlet_prefix))
    val passthroughextensions = metadata -- reservedkeys
    val descriptorjson = _descriptor_json(defaultcomponent, component, version, passthroughextensions, componentletnames, metadata)
    CozyPackageMetadata(
      component = component,
      extensions =
        if (hascmlstylesnapshot || canonicalcomponent) passthroughextensions
        else passthroughextensions + (_descriptor_json_key -> descriptorjson),
      config = Map.empty
    )
  }

  def hasCmlStyleSnapshot(file: File): Boolean =
    IO.read(file).contains("\"componentStyle\"")

  private def _componentlet_names(metadata: Map[String, String]): Vector[String] = {
    val fromlist = metadata
      .get(_componentlets_key)
      .toVector
      .flatMap(_.split(",").toVector)
      .map(_.trim)
      .filter(_.nonEmpty)
    val fromkeys = metadata.keysIterator
      .filter(_.startsWith(_componentlet_prefix))
      .flatMap { key =>
        key.stripPrefix(_componentlet_prefix).split("\\.", 2).headOption
      }
      .toVector
      .map(_.trim)
      .filter(_.nonEmpty)
    (fromlist ++ fromkeys).distinct.sorted.toVector
  }

  private def _descriptor_json(
    carname: String,
    component: String,
    version: String,
    rootmetadata: Map[String, String],
    componentletnames: Vector[String],
    metadata: Map[String, String]
  ): String = {
    val componentlets = componentletnames.map { name =>
      val prefix = s"${_componentlet_prefix}$name."
      val fields = metadata.collect {
        case (key, value) if key.startsWith(prefix) => key.stripPrefix(prefix) -> value
      }.toVector.sortBy(_._1)
      name -> fields
    }
    val rootfields = rootmetadata.toVector.filterNot { case (key, _) =>
      key == "name" || key == "version" || key == "component"
    }.sortBy(_._1)
    val rootjson = _json_fields(Vector(
      ("name", carname),
      ("version", version),
      ("component", component)
    ) ++ rootfields)
    val componentletsjson = componentlets.map { case (name, fields) =>
      _json_fields(Vector(("name", name)) ++ fields)
    }.mkString("[", ",", "]")
    s"""${rootjson.dropRight(1)},"componentlets":$componentletsjson}"""
  }

  private def _json_fields(fields: Vector[(String, String)]): String =
    fields.map { case (key, value) =>
      s"${_json_string(key)}:${_json_string(value)}"
    }.mkString("{", ",", "}")

  private def _json_string(value: String): String = {
    val builder = new StringBuilder
    builder.append('"')
    value.foreach {
      case '"' => builder.append("\\\"")
      case '\\' => builder.append("\\\\")
      case '\b' => builder.append("\\b")
      case '\f' => builder.append("\\f")
      case '\n' => builder.append("\\n")
      case '\r' => builder.append("\\r")
      case '\t' => builder.append("\\t")
      case c if c < ' ' => builder.append(f"\\u${c.toInt}%04x")
      case c => builder.append(c)
    }
    builder.append('"')
    builder.result()
  }
}

private[cozy] object CozySbtBridge {
  private val _legacy_development_project_command = Seq(
    "sbt", "--batch", "-Dsbt.server.autostart=false", "-Dsbt.supershell=false"
  )

  private val _legacy_coursier_repositories = Seq(
    "--repository", "central",
    "--repository", "https://www.simplemodeling.org/repository/maven",
    "--repository", "https://raw.github.com/asami/maven-repository/2020/releases",
    "--repository", "https://raw.github.com/asami/maven-repository/2025/releases",
    "--repository", "https://maven.pkg.github.com/asami/maven-repository"
  )

  private val _legacy_coursier_channels = Seq(
    "--channel", "https://www.simplemodeling.org/repository/cozy/coursier-channel.json"
  )

  private[cozy] def launcherCommand(version: String): Seq[String] =
    Seq("cozy", "--runtime", version)

  private[cozy] def launcherCommandForCncf(version: String): Seq[String] =
    Seq("cozy", "--cozy-for-cncf", version)

  private[cozy] def legacyCoursierCommand(version: String): Seq[String] = {
    val launcher = sys.env.getOrElse("SBT_COZY_COURSIER_COMMAND", "cs")
    Seq(launcher, "launch") ++ _legacy_coursier_channels ++ _legacy_coursier_repositories ++
      Seq("cozy", "--", "--runtime", version)
  }

  private[cozy] def legacyRoute(value: Option[String]): String =
    value.map(_.trim.toLowerCase).filter(_.nonEmpty).getOrElse("launcher") match {
      case "launcher" => "launcher"
      case "cs" => "cs"
      case "sbt" => "sbt"
      case other => sys.error(s"[sbt-cozy] unsupported SBT_COZY_LEGACY_DELEGATE_ROUTE: $other")
    }

  def resolveGenerate(
    basedir: File,
    explicitProjectDir: Option[File],
    delegatecommand: Seq[String],
    source: File,
    savedir: File,
    settings: Map[String, String] = Map.empty
  ): DelegateExecution = {
    val command = _generation_command(settings)
    val request = _request(
      action = "generate",
      arguments = Vector(
        command,
        source.getAbsolutePath,
        "--save",
        savedir.getAbsolutePath
      )
    )
    _resolve(basedir, explicitProjectDir, delegatecommand, request.copy(settings = _project_settings(basedir, settings)))
  }

  def rebindGenerationProvenance(
    delegatedProvenance: File,
    delegatedOutputRoot: File,
    projectRoot: File,
    baseDirectory: File,
    delegateProjectDirectory: Option[File],
    delegateCommand: Seq[String],
    log: Logger
  ): Unit =
    _run(
      _request(
        action = "rebind-generation-provenance",
        arguments = Vector(
          "--delegated-provenance", delegatedProvenance.getAbsolutePath,
          "--delegated-output-root", delegatedOutputRoot.getAbsolutePath,
          "--project-root", projectRoot.getAbsolutePath
        )
      ),
      baseDirectory,
      delegateProjectDirectory,
      delegateCommand,
      log
    )

  def aggregateRebindGenerationProvenance(
    delegatedInputs: Seq[(File, File)],
    projectRoot: File,
    baseDirectory: File,
    delegateProjectDirectory: Option[File],
    delegateCommand: Seq[String],
    log: Logger
  ): Unit =
    _run(
      _request(
        action = "aggregate-rebind-generation-provenance",
        arguments = Vector(
          "--delegated-inputs-json",
          delegatedInputs.map { case (delegatedprovenance, delegatedoutputroot) =>
            s"""{"delegatedProvenance":${_json(delegatedprovenance.getAbsolutePath)},"delegatedOutputRoot":${_json(delegatedoutputroot.getAbsolutePath)}}"""
          }.mkString("[", ",", "]"),
          "--project-root", projectRoot.getAbsolutePath
        )
      ),
      baseDirectory,
      delegateProjectDirectory,
      delegateCommand,
      log
    )

  def prepareDevelopmentRuntimeEvidence(
    projectDir: File,
    runtimeClasspathFile: File,
    output: File,
    baseDir: File,
    delegateProjectDir: Option[File],
    delegateCommand: Seq[String],
    log: Logger,
    cmlSourceDir: Option[File] = None
  ): Unit =
    _run(
      _request(
        action = "prepare-development-runtime-evidence",
        arguments = Vector(
          "--project-dir", projectDir.getAbsolutePath,
          "--runtime-classpath-file", runtimeClasspathFile.getAbsolutePath,
          "--save", output.getAbsolutePath
        ) ++ _cml_source_dir_args(cmlSourceDir)
      ),
      baseDir,
      delegateProjectDir,
      delegateCommand,
      log
    )

  def writeComponentSourceArchive(
    projectDir: File,
    output: File,
    baseDir: File,
    delegateProjectDir: Option[File],
    delegateCommand: Seq[String],
    log: Logger
  ): Unit =
    _run(
      _request(
        action = "write-component-source-archive",
        arguments = Vector(
          "--project-dir", projectDir.getAbsolutePath,
          "--save", output.getAbsolutePath
        )
      ),
      baseDir,
      delegateProjectDir,
      delegateCommand,
      log
    )

  def writeComponentReleaseSource(
    projectdir: File,
    output: File,
    mode: String,
    license: String,
    managedmainsources: Seq[File],
    managedmainroots: Seq[File],
    managedtestsources: Seq[File],
    managedtestroots: Seq[File],
    compilescalacoptions: Seq[String],
    testscalacoptions: Seq[String],
    dependencies: Seq[String],
    generators: Seq[String],
    verifyexisting: Boolean,
    basedir: File,
    delegateprojectdir: Option[File],
    delegatecommand: Seq[String],
    log: Logger
  ): Unit = {
    val evidence =
      "{\"compileScalacOptions\":" + _json_array(compilescalacoptions) +
        ",\"testScalacOptions\":" + _json_array(testscalacoptions) +
        ",\"dependencies\":" + _json_array(dependencies) +
        ",\"generators\":" + _json_array(generators) + "}"
    val args = Vector(
      "--project-dir", projectdir.getAbsolutePath,
      "--save", output.getAbsolutePath,
      "--mode", mode,
      "--license", license,
      "--managed-main-sources", _json_array(managedmainsources.map(_.getAbsolutePath)),
      "--managed-main-roots", _json_array(managedmainroots.map(_.getAbsolutePath)),
      "--managed-test-sources", _json_array(managedtestsources.map(_.getAbsolutePath)),
      "--managed-test-roots", _json_array(managedtestroots.map(_.getAbsolutePath)),
      "--build-evidence", evidence
    ) ++ (if (verifyexisting) Vector("--verify-existing", "true") else Vector.empty)
    _run(
      _request(action = "write-component-release-source", arguments = args),
      basedir,
      delegateprojectdir,
      delegatecommand,
      log
    )
  }

  def packageCar(
    archive: File,
    mainjar: File,
    libjars: Seq[File],
    spijars: Seq[File],
    componentapidescriptor: Option[File],
    modelmetadata: Seq[File],
    abimanifestoutput: File,
    projectdir: File,
    name: String,
    version: String,
    component: String,
    extensions: Map[String, String],
    config: Map[String, String],
    basedir: File,
    delegateprojectdir: Option[File],
    delegatecommand: Seq[String],
    log: Logger,
    scaladocdir: Option[File] = None,
    releasesourcedir: Option[File] = None,
    releasesourceverification: Option[CozyReleaseSourceVerification] = None,
    sourceBuildVersions: Option[(String, String)] = None,
    composition: Option[File] = None,
    cmlSourceDir: Option[File] = None
  ): Unit = {
    if (releasesourcedir.isDefined != releasesourceverification.isDefined)
      sys.error("[sbt-cozy] release-source packaging requires directory and verification inputs together")
    _run(
      _request(
        action = "package-car",
        arguments =
          Vector(
            "--save",
            archive.getAbsolutePath,
            "--main-jar",
            mainjar.getAbsolutePath,
            "--name",
            name,
            "--version",
            version,
            "--component",
            component
          ) ++
            _csv_arg("lib-jars", libjars.map(_.getAbsolutePath)) ++
            _csv_arg("spi-jars", spijars.map(_.getAbsolutePath)) ++
            componentapidescriptor.toVector.flatMap(file => Vector("--component-api-descriptor", file.getAbsolutePath)) ++
            _csv_arg("model-metadata", modelmetadata.map(_.getAbsolutePath)) ++
            Vector("--abi-manifest-output", abimanifestoutput.getAbsolutePath) ++
            Vector("--project-dir", projectdir.getAbsolutePath) ++
            _cml_source_dir_args(cmlSourceDir) ++
            CozySourceBuildPackaging.arguments(sourceBuildVersions) ++
            scaladocdir.toVector.flatMap(directory => Vector("--scaladoc-dir", directory.getAbsolutePath)) ++
            composition.toVector.flatMap(file => Vector("--composition", file.getAbsolutePath)) ++
            releasesourcedir.toVector.flatMap(directory => Vector("--release-source-dir", directory.getAbsolutePath)) ++
            releasesourceverification.toVector.flatMap { verification =>
              Vector(
                "--release-source-managed-main-sources", _json_array(verification.managedmainsources.map(_.getAbsolutePath)),
                "--release-source-managed-main-roots", _json_array(verification.managedmainroots.map(_.getAbsolutePath)),
                "--release-source-managed-test-sources", _json_array(verification.managedtestsources.map(_.getAbsolutePath)),
                "--release-source-managed-test-roots", _json_array(verification.managedtestroots.map(_.getAbsolutePath)),
                "--release-source-build-evidence",
                "{\"compileScalacOptions\":" + _json_array(verification.compilescalacoptions) +
                  ",\"testScalacOptions\":" + _json_array(verification.testscalacoptions) +
                  ",\"dependencies\":" + _json_array(verification.dependencies) +
                  ",\"generators\":" + _json_array(verification.generators) + "}"
              )
            } ++
            _map_arg("extensions", extensions) ++
            _map_arg("config", config)
      ),
      basedir,
      delegateprojectdir,
      delegatecommand,
      log
    )
  }

  def buildComponentApiJar(
    output: File,
    mainjar: File,
    descriptor: File,
    basedir: File,
    delegateprojectdir: Option[File],
    delegatecommand: Seq[String],
    log: Logger
  ): Unit = {
    _run(
      _request(
        action = "component-api-jar",
        arguments = Vector(
          "--save", output.getAbsolutePath,
          "--main-jar", mainjar.getAbsolutePath,
          "--descriptor", descriptor.getAbsolutePath
        )
      ),
      basedir,
      delegateprojectdir,
      delegatecommand,
      log
    )
  }

  def resolveComponentApiDependencies(
    consumerdescriptor: File,
    dependencies: Seq[(CarDependency, File)],
    outputdir: File,
    assemblydescriptor: Option[File],
    basedir: File,
    delegateprojectdir: Option[File],
    delegatecommand: Seq[String],
    log: Logger
  ): Unit = {
    val dependencyargs = _component_api_dependency_arguments(dependencies)
    _run(
      _request(
        action = "resolve-component-api-dependencies",
        arguments = Vector(
          "--consumer-descriptor", consumerdescriptor.getAbsolutePath,
          "--output-dir", outputdir.getAbsolutePath
        ) ++ dependencyargs ++ assemblydescriptor.toVector.flatMap(file => Vector("--assembly-descriptor", file.getAbsolutePath))
      ),
      basedir,
      delegateprojectdir,
      delegatecommand,
      log
    )
  }

  private[cozy] def _component_api_dependency_arguments(
    dependencies: Seq[(CarDependency, File)]
  ): Vector[String] =
    dependencies.toVector.flatMap { case (dependency, archive) =>
      val coordinate = CarComponentIdentityAdapter._require_release(dependency)
      Vector(
        "--dependency",
        s"${coordinate.identity.mavenGroupId()}\t${coordinate.identity.componentId().localId().value()}\t${coordinate._release}\t${archive.getAbsoluteFile.toPath.normalize}"
      )
    }

  def packageSar(
    archive: File,
    sourcedir: File,
    sourceFiles: Seq[String],
    extensionJars: Seq[File],
    applicationConf: Option[File],
    basedir: File,
    delegateprojectdir: Option[File],
    delegatecommand: Seq[String],
    log: Logger
  ): Unit = {
    _run(
      _request(
        action = "package-sar",
        arguments =
          Vector(
            "--save",
            archive.getAbsolutePath,
            "--source-dir",
            sourcedir.getAbsolutePath
          ) ++
            _csv_arg("source-files", sourceFiles) ++
            _csv_arg("extension-jars", extensionJars.map(_.getAbsolutePath)) ++
            applicationConf.toVector.flatMap(f => Vector("--application-conf", f.getAbsolutePath))
      ),
      basedir,
      delegateprojectdir,
      delegatecommand,
      log
    )
  }

  private[cozy] def _publish_car_arguments(
    projectdir: File,
    warehousedir: File,
    name: String,
    version: String,
    archive: File,
    modelmetadata: Option[File],
    localpublication: Boolean
  ): Vector[String] =
    Vector(
      projectdir.getAbsolutePath,
      "--warehouse",
      warehousedir.getAbsolutePath,
      "--name",
      name,
      "--version",
      version,
      "--car",
      archive.getAbsolutePath
    ) ++ modelmetadata.toVector.flatMap(file => Vector("--model-metadata", file.getAbsolutePath)) ++
      (if (localpublication) Vector("--local-publication") else Vector.empty)

  private[cozy] def _publish_sar_arguments(
    projectdir: File,
    warehousedir: File,
    name: String,
    version: String,
    archive: File,
    localpublication: Boolean
  ): Vector[String] =
    Vector(
      projectdir.getAbsolutePath,
      "--warehouse",
      warehousedir.getAbsolutePath,
      "--name",
      name,
      "--version",
      version,
      "--sar",
      archive.getAbsolutePath
    ) ++ (if (localpublication) Vector("--local-publication") else Vector.empty)

  def publishCar(
    projectdir: File,
    warehousedir: File,
    name: String,
    version: String,
    archive: File,
    modelmetadata: Option[File],
    localpublication: Boolean,
    basedir: File,
    delegateprojectdir: Option[File],
    delegatecommand: Seq[String],
    log: Logger
  ): Unit = {
    _run(
      _request(
        action = "publish-car",
        arguments = _publish_car_arguments(projectdir, warehousedir, name, version, archive, modelmetadata, localpublication)
      ),
      basedir,
      delegateprojectdir,
      delegatecommand,
      log
    )
  }

  def publishSar(
    projectdir: File,
    warehousedir: File,
    name: String,
    version: String,
    archive: File,
    localpublication: Boolean,
    basedir: File,
    delegateprojectdir: Option[File],
    delegatecommand: Seq[String],
    log: Logger
  ): Unit = {
    _run(
      _request(
        action = "publish-sar",
        arguments = _publish_sar_arguments(projectdir, warehousedir, name, version, archive, localpublication)
      ),
      basedir,
      delegateprojectdir,
      delegatecommand,
      log
    )
  }

  def distributeSamples(
    projectDir: File,
    warehouseDir: File,
    name: String,
    publicationPath: Option[String],
    version: String,
    samplesDir: Option[File],
    dryRun: Boolean,
    basedir: File,
    delegateprojectdir: Option[File],
    delegatecommand: Seq[String],
    log: Logger
  ): Unit = {
    _run(
      _request(
        action = "distribute-samples",
        arguments =
          Vector(
            projectDir.getAbsolutePath,
            "--warehouse",
            warehouseDir.getAbsolutePath,
            "--name",
            name,
            "--version",
            version
          ) ++
            publicationPath.toVector.flatMap(x => Vector("--path", x)) ++
            samplesDir.toVector.flatMap(f => Vector("--samples-dir", f.getAbsolutePath)) ++
            (if (dryRun) Vector("--dry-run") else Vector.empty)
      ),
      basedir,
      delegateprojectdir,
      delegatecommand,
      log
    )
  }

  def publishProject(
    projectDir: File,
    savedir: File,
    kind: Option[String],
    name: String,
    title: Option[String],
    publicationPath: Option[String],
    organization: String,
    version: String,
    scalaVersion: String,
    sbtVersion: String,
    basedir: File,
    delegateprojectdir: Option[File],
    delegatecommand: Seq[String],
    log: Logger
  ): Unit = {
    _run(
      _request(
        action = "publish-project",
        arguments =
          Vector(
            projectDir.getAbsolutePath,
            "--save",
            savedir.getAbsolutePath,
            "--name",
            name,
            "--organization",
            organization,
            "--version",
            version,
            "--scala-version",
            scalaVersion,
            "--sbt-version",
            sbtVersion
          ) ++
            kind.toVector.flatMap(x => Vector("--kind", x)) ++
            title.toVector.flatMap(x => Vector("--title", x)) ++
            publicationPath.toVector.flatMap(x => Vector("--path", x))
      ),
      basedir,
      delegateprojectdir,
      delegatecommand,
      log
    )
  }

  def indexWarehouse(
    warehouseDir: File,
    savedir: File,
    name: String,
    title: Option[String],
    mavenCoordinates: Seq[String],
    repositoryArtifacts: Seq[String],
    repositoryModules: Seq[String],
    downloadSamples: Seq[String],
    basedir: File,
    delegateprojectdir: Option[File],
    delegatecommand: Seq[String],
    log: Logger
  ): Unit = {
    _run(
      _request(
        action = "index-warehouse",
        arguments =
          Vector(
            warehouseDir.getAbsolutePath,
            "--save",
            savedir.getAbsolutePath,
            "--name",
            name
          ) ++
            title.toVector.flatMap(x => Vector("--title", x)) ++
            _csv_arg("maven-coordinates", mavenCoordinates) ++
            _csv_arg("repository-artifacts", repositoryArtifacts) ++
            _csv_arg("repository-modules", repositoryModules) ++
            _csv_arg("download-samples", downloadSamples)
      ),
      basedir,
      delegateprojectdir,
      delegatecommand,
      log
    )
  }

  private def _run(
    request: BridgeRequest,
    basedir: File,
    delegateprojectdir: Option[File],
    delegatecommand: Seq[String],
    log: Logger
  ): Unit = {
    val execution = _resolve(basedir, delegateprojectdir, delegatecommand, request)
    val outlines = scala.collection.mutable.ArrayBuffer.empty[String]
    val errlines = scala.collection.mutable.ArrayBuffer.empty[String]
    val exit = Process(execution.command, execution.cwd).!(ProcessLogger(
      out => {
        outlines += out
        log.debug(s"[sbt-cozy/cozy] $out")
      },
      err => {
        errlines += err
        log.warn(s"[sbt-cozy/cozy] $err")
      }
    ))
    if (exit != 0) {
      val details = (outlines ++ errlines).takeRight(40).mkString("\n")
      sys.error(
        s"""[sbt-cozy] cozy packaging delegate failed (${exit})
           |[sbt-cozy] command: ${execution.command.mkString(" ")}
           |[sbt-cozy] cwd: ${execution.cwd.getAbsolutePath}
           |[sbt-cozy] recent logs:
           |${details}""".stripMargin
      )
    }
  }

  private[cozy] final case class DelegateExecution(cwd: File, command: Seq[String])
  private case class BridgeRequest(action: String, arguments: Vector[String], settings: Map[String, String] = Map.empty)

  private[cozy] def renderRequestJsonForTest(action: String, arguments: Vector[String], settings: Map[String, String] = Map.empty): String =
    _render_request_json(BridgeRequest(action, arguments, settings))

  private[cozy] def resolveForTest(
    basedir: File,
    delegateprojectdir: Option[File],
    delegatecommand: Seq[String],
    action: String,
    arguments: Vector[String],
    legacyroute: Option[String] = None
  ): (File, Seq[String]) = {
    val execution = _resolve(basedir, delegateprojectdir, delegatecommand, _request(action, arguments), legacyroute)
    execution.cwd -> execution.command
  }

  private def _resolve(
    basedir: File,
    explicitprojectdir: Option[File],
    delegatecommand: Seq[String],
    request: BridgeRequest,
    legacyroute: Option[String] = sys.env.get("SBT_COZY_LEGACY_DELEGATE_ROUTE")
  ): DelegateExecution = {
    val requestfile = _write_request_file(request)
    val route = legacyRoute(legacyroute)
    explicitprojectdir match {
      case Some(cozydir) =>
        if (!cozydir.isDirectory || !(cozydir / "build.sbt").isFile)
          sys.error(s"[sbt-cozy] cozyDelegateProjectDir is not a valid cozy project: ${cozydir.getAbsolutePath}")
        route match {
          case "cs" => sys.error("[sbt-cozy] legacy cs route conflicts with cozyDelegateProjectDir.")
          case "sbt" =>
            val runmainargs = Vector("sbt-bridge", "v1", "--request", requestfile.getAbsolutePath).
              map(_legacy_quote).mkString(" ")
            DelegateExecution(cozydir, _legacy_development_project_command :+ s"runMain cozy.Cozy $runmainargs")
          case _ =>
            val prefix = if (delegatecommand.headOption.contains("cozy")) delegatecommand else Seq("cozy")
            DelegateExecution(
              basedir,
              prefix ++ Seq("--runtime-dev-dir", cozydir.getAbsolutePath,
                "sbt-bridge", "v1", "--request", requestfile.getAbsolutePath)
            )
        }
      case None =>
        if (route == "sbt")
          sys.error("[sbt-cozy] legacy sbt route requires cozyDelegateProjectDir.")
        val commandprefix = if (delegatecommand.nonEmpty) delegatecommand else Seq("cozy")
        DelegateExecution(basedir, commandprefix ++ Seq("sbt-bridge", "v1", "--request", requestfile.getAbsolutePath))
    }
  }

  private def _legacy_quote(s: String): String =
    "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

  private def _request(action: String, arguments: Vector[String]): BridgeRequest =
    BridgeRequest(action, arguments)

  private def _generation_command(settings: Map[String, String]): String =
    settings.get(CozyGenerationVersionContract.TARGET_KEY).
      map(_.trim.toLowerCase(java.util.Locale.ROOT)) match {
        case Some("library") => "modeler-scala-value"
        case _ => "modeler-scala"
      }

  private def _project_settings(basedir: File, settings: Map[String, String]): Map[String, String] =
    settings + ("sbt.project_dir" -> basedir.getAbsoluteFile.toPath.normalize.toString)

  private def _write_request_file(request: BridgeRequest): File = {
    val path = Files.createTempFile("sbt-cozy-bridge-", ".json")
    Files.write(path, _render_request_json(request).getBytes(StandardCharsets.UTF_8))
    path.toFile.getAbsoluteFile
  }

  private def _render_request_json(request: BridgeRequest): String =
    s"""{
       |  "version": "v1",
       |  "action": ${_json(request.action)},
       |  "arguments": ${request.arguments.map(_json).mkString("[", ", ", "]")},
       |  "settings": ${_json_map(request.settings)}
       |}
       |""".stripMargin

  private def _json(s: String): String =
    "\"" + s.flatMap {
      case '\\' => "\\\\"
      case '"' => "\\\""
      case '\n' => "\\n"
      case '\r' => "\\r"
      case '\t' => "\\t"
      case c => c.toString
    } + "\""

  private def _json_array(values: Seq[String]): String =
    values.map(_json).mkString("[", ",", "]")

  private def _json_map(values: Map[String, String]): String =
    values.toVector.sortBy(_._1).map { case (k, v) => s"${_json(k)}: ${_json(v)}" }.mkString("{", ", ", "}")

  private def _cml_source_dir_args(sourcedir: Option[File]): Vector[String] =
    sourcedir.toVector.flatMap(directory =>
      Vector("--cml-source-dir", directory.toPath.toAbsolutePath.normalize().toString)
    )

  private def _csv_arg(name: String, values: Seq[String]): Vector[String] =
    if (values.isEmpty) Vector.empty else Vector(s"--${name}", values.mkString(","))

  private def _map_arg(name: String, values: Map[String, String]): Vector[String] =
    if (values.isEmpty) Vector.empty
    else Vector(s"--${name}", _json_map(values))
}

private[cozy] object CozyPackaging {
  def collectDocs(docsDir: File): Seq[(File, String)] = {
    if (!docsDir.exists()) {
      Seq.empty
    } else {
      (docsDir ** "*.md").get
        .filter(_.isFile)
        .sortBy(_.getAbsolutePath)
        .map(file => file -> relativepath(docsDir, file))
    }
  }

  def relativepath(basedir: File, file: File): String = {
    IO.relativize(basedir, file).getOrElse(file.getName).replace('\\', '/')
  }
}
