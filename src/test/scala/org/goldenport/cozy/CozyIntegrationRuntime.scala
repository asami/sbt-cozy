package org.goldenport.cozy

import java.nio.file.{Files, Path}

private[cozy] object CozyIntegrationRuntime {
  def delegateCommand(classpath: String): Seq[String] =
    Seq("java", "-cp", classpath, "cozy.Cozy") ++ catalogArguments

  def catalogArguments: Seq[String] =
    sys.props.get("cozy.integration.compatibility.catalog").toVector.flatMap { value =>
      val path = Path.of(value).toAbsolutePath.normalize()
      require(Files.isRegularFile(path), s"Cozy integration compatibility catalog is missing: $path")
      Vector("--compatibility-catalog", path.toString)
    }
}
