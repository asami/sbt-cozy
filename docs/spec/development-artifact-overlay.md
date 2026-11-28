# Development artifact overlay

Status: implementation in progress; qualification is required before use.
The explicit selection journal dated 2026-11-12 controls this design.

## Ownership and transport

CNCF admits and launches the scoped SBT operation using
`cncf.scoped-sbt-input.v1`. Its input file is passed by the per-build system
property `sm.artifact.selection`. sm-workflow owns lifecycle and the immutable
selection; sbt-cozy interprets that file, applies the selection to the loaded
build and reports actual results. An absent property leaves ordinary sbt
behavior unchanged. A present but invalid, foreign, inconsistent or unavailable
input fails rather than falling back to ordinary dependencies.

The CNCF envelope contains `schema`, `kind`, `component`, `buildWorkspace`,
`ownerWorkspace`, `scope` and `selection`; producer input also contains
`publication`, `repository` and `staging`. CNCF workspace values are identities,
not paths. Paths in the adapter's nested data must be explicitly provided and
validated against their admitted roots. IDs follow the CNCF transport's ASCII
and length constraints. The input is a regular UTF-8 JSON file no larger than
64 KiB.

## Adapter design boundary

The nested JSON object is `cozyArtifact` with schema
`sbt-cozy.development-artifact.v1`. It contains absolute `buildRoot`,
`ownerRoot`, `repositoryRoot`, `resultFile`, copies of `component`,
`buildWorkspace`, `ownerWorkspace`, `scope`, and `selection`, and an array `mappings`. Each
mapping has `requested` and `selected` objects, each with `organization`,
`module` (the exact resolved, cross-versioned module name) and `version`, plus
`jar` and `ivy` paths plus `publication` and `publicationSelection` identities
for the selected publication. The producing selection may differ from the
consuming selection. For a producer, it also
contains `producer` with `organization`, `module`, `version`, `jar`, and `ivy`;
the declared selected version is
`originalVersion-smdev-{scopeLength}-{scope}-{publicationLength}-{publication}`;
lengths count ASCII characters and disambiguate identifiers containing hyphens.
Paths are absolute and must resolve under the owner root. The repository and
staging envelope values are owner-relative paths. Producer output paths identify
the final Ivy-layout files inside that repository. The result file is an actual
output record and is not selection authority.

The nested versioned adapter contract must identify both actual build and owner
roots, agree with the envelope identities and bind a selection to the exact
requested and selected organization, module, version and cross-module names.
It must explicitly identify the scope-private repository and result paths; the
producer contract also declares the producer module, output and publication.
Validate roots and paths, including traversal and symlinks, before use. A
consumer must reject a selection whose completed publication, Ivy descriptor or
JAR is unavailable or contradicts the supplied mapping. There is no automatic
latest lookup, mutable ambient selection, or second authoritative ledger.

Consumers explicitly enable `CozyDevelopmentArtifactsPlugin`, which does not
activate Cozy generation. `cozyDevelopmentDependency` maps an explicitly
wrapped direct dependency, and `cozyDevelopmentModules` declares expected
original coordinates including transitive-only mappings. The plugin adds the
private resolver and selected overrides. It must detect conflicting effective
project and configuration settings, rather than discard authored overrides.
An absent property preserves ordinary resolution. No ordinary baseline update
is required: an original coordinate may never have been published.

A consumer opts in explicitly, including transitive-only expected modules:

```scala
enablePlugins(org.goldenport.cozy.CozyDevelopmentArtifactsPlugin)
libraryDependencies += cozyDevelopmentDependency("example" %% "a" % "1.0").value
cozyDevelopmentModules += ("example" %% "a" % "1.0")
```

A transitive-only module is listed in `cozyDevelopmentModules` but is not added
to `libraryDependencies`. Producer builds enable the same plugin and call
`smDevelopmentArtifactPublish` with a producer input. Any selected direct
producer dependencies use the helper as well, so publication metadata carries
the selected revisions.

Every declared mapping must occur in the actual graph and selected Compile/Test
classpath. No transitive mapping is injected as a direct dependency. Reports
must identify actual project, configuration, resolved coordinates, classpath
origins and outcomes; cached copies are acceptable when attributable to the
selected immutable JAR. Undeclared project references, sbt-plugin/meta-build
mappings and unmanaged JARs are rejected. The generator resolution report
preserves its ordinary and classified artifacts as distinct identities. Builds that replace the plugin validation tasks, compile/test wrappers or
Runtime dependency-classpath wrapper are unsupported. The initial scope is ordinary JVM
libraries and Scala-cross modules.

The fixed `smDevelopmentArtifactPublish` task compiles and packages the producer
using its selected dependencies, writes matching Ivy metadata and the JAR to a
scope-private staging area, and promotes a complete publication into the
explicit private repository without overwriting a coordinate. Coordinates bind
the explicit scope and publication and preserve the exact ordinary Scala-cross
module identity. Selecting sbt-plugin or meta-build dependencies is unsupported.
The sbt-cozy plugin's own eventual normal delivery uses its actual SBT/Scala
cross-version coordinates separately from this selection boundary.
Incomplete staging is never selectable. The producer report records actual
origin, effective dependencies and output paths. This task does not call or
change ordinary `publishLocal`.

The completion record identifies its schema, scope, publication, producer
selection and actual Ivy coordinates and dependencies. Consumers compare these
fields against the explicit mapping and descriptor before using the artifact.

## Version 2 batch and generator selection

The in-progress `sbt-cozy.development-artifact.v2` producer retains the same
envelope and root constraints. Its `producers` array contains explicit `project`,
`organization`, exact cross-versioned `module`, selected `version`, `jar` and
`ivy` for every member. Project IDs and module coordinates must be unique.
Project references are limited to declared projects in the same build. All
declared projects are packaged before promotion; cross-member metadata binds the
selected revisions. Each member has a v2 control record and the common record
at `.batches/<scope>/<publication>/completed.json` is written only after all
members have been promoted. A consumer verifies the entire declared batch,
including every member's JAR, descriptor and control, before selecting a member.
An interrupted publication remains unavailable; reusing its claimed identity is
not a recovery mechanism.

A v2 consumer can supply a separate `generator` object with `cozyVersion`,
`modelerVersion`, `batch` and `mappings` using the same mapping fields described
above. Generator mappings must belong to the named completed v2 batch. The
versions specify the original Cozy and SimpleModeler roots; selected mappings
override those exact roots or their development closure. SBT resolves this graph
separately from the consumer graph. For selected development modules, the
resolver's JAR is compared with the immutable private publication and the child
JVM uses the private JAR. Resolution evidence records both the resolver path and
the launch path. Ordinary modules use their resolved paths.

With both plugins enabled, the selected Cozy path uses the fixed `cozy.Cozy`
entry point and `sbt-bridge v3 --request` for development generation. The
selected producer uses one public SBT `DependencyResolution.update`; the v3
resolution is constructed in memory from that operation and compared with the
child's `receivedResolution`. The request contains `version`, `action`,
`selection`, `roots`, `resolution`, `batchRecord`, `arguments` and `settings`.
The resolution includes request roots, exact overrides, requested configurations,
public report rows and callers, module and artifact identities, dependency
edges, ordered runtime artifact keys, producer JVM facts and resolver
configuration. A key includes selected module, artifact name, type, extension,
classifier and extra attributes. Report rows preserve actual target revisions,
eviction and missing-artifact information and resolver names; JavaFX classifier
artifacts and self-edges remain part of the selected closure. The fixed child
reports its actual classpath, loaded origins, Cozy and SimpleModeler BuildInfo,
generation outcome and file inventory. The parent reconciles these with the
current in-memory producer resolution and actual files.

The v3 batch is the complete immutable publication, recorded at
`.batches/<scope>/<publication>/completed-v3.json`. Each member supplies a
module with exact organization, name, selected and base versions, Ivy descriptor
and v3 control paths, plus all published artifact keys and publication files.
The control is `completed-v3.json` in the member revision directory. All batch
members, controls, artifact files and Ivy declarations are checked even when a
consumer selects only a subset. Consumer resolution artifacts additionally carry
the actual resolver file, launch file and runtime flag; these are per-operation
facts and are not fields of the immutable published artifact. Runtime classpath
order comes from the selected SBT report. Development artifact resolver and
launch bytes must agree. Ordinary and legacy v1/v2 input behavior remains
available, and no ordinary baseline resolution is required.

Cozy validates structural consistency and observes the actual child JVM,
origins, backend and generated files. The SBT adapter owns the public update and
must correlate its result with that child. A JSON claim alone does not establish
that SBT performed the update. Internal resolver profile traces and a separate
effective-POM engine are not required; raw dependency expressions and optional
diagnostics are not invented. Invalid inputs, inconsistent or incomplete
batches, resolution conflicts and failed generation fail rather than falling
back to the ordinary launcher. Selection changes take effect on a new SBT
invocation or supported reload; removing the property detaches selection on the
next invocation.

The v3 path is under implementation and remains unqualified. Actual native
checks, independent review, commit and normal local plugin publication are
required before delivery; the contract description is not evidence they passed.

## Qualification

### Consumer ProjectRefs

A consumer that already depends on a rules project or an explicitly selected
source project can retain those references by declaring
`cozyDevelopmentProjectReferences` in that project's build settings. This
contract uses the existing native v1/v2 input and its immutable mappings; it
does not require another envelope field. Its default `None` retains the
standalone consumer checks, producer checks and ordinary no-selection behavior.

`Some(references)` enables scoped consumer admission. Each `ProjectReference`
binds the resolved SBT `ProjectRef` (canonical build URI and project ID), exact
Scala-cross `Coordinate`, original configuration mapping string and role. The
declarations must match all actual direct project references once each. A
different build, project, configuration, role or coordinate fails. External
`RootProject` dependencies are checked using the actual project ID to which
SBT resolved them, rather than treating every external root as the same project.

The `scalafix` role accepts only the isolated `scalafix` configuration, spelled
`scalafix` or `scalafix->compile` to match the authored dependency. The `source`
role requires both `compile->compile` and `runtime->runtime`, with no additional
mapping. These are the two supported roles. The rules product must be absent
from Compile, Test and Runtime. A source project must occur exactly once in each
of those affected classpaths, as either its actual Compile `classDirectory` or
its actual Compile `packageBin` JAR. This permits a consumer to replace the
source class directory with that exact attributed package JAR in Compile while
Test and Runtime retain the source classes.

For an opted-in project, `cozyDevelopmentModules` also identifies which native
selection mappings participate in that project. Each participating original
coordinate must be exact and its selected JAR must resolve and occur in the
affected classpaths. A helper project may declare no participating modules;
its report must then contain none of the selected modules. Opting out of a
module declaration cannot hide a selected dependency that actually resolved.

For example, a build with a same-build rules project and a registered external
source project can declare their existing dependencies as follows. The source
URI, resolved project ID and coordinates must be those of the selected build.

```scala
import org.goldenport.cozy.CozyDevelopmentArtifactsPlugin.autoImport._
import org.goldenport.cozy.CozyDevelopmentArtifactOverlay.{ProjectReference, Coordinate}

// Inside the consumer project's settings:
cozyDevelopmentProjectReferences := Some(Seq(
  ProjectReference(ProjectRef(thisProjectRef.value.build, "scalaLintRules"),
    Coordinate("org.simplemodeling", "scala-lint-rules_2.13", "0.1.0-SNAPSHOT"),
    "scalafix", "scalafix"),
  ProjectReference(registeredCncfProjectRef,
    Coordinate("org.goldenport", "goldenport-cncf_3", "0.5.6-SNAPSHOT"),
    "compile->compile;runtime->runtime", "source")
))
```

Admission does not add or rewrite `.dependsOn`, dependency mappings, or
classpath tasks. Every opted-in project supplies its own declarations, including
helper projects enabled by a shared plugin. A project with no references can
use `Some(Seq.empty)` while retaining explicit selected-module participation.

The plugin obtains the actual referenced project's module identity, class
directory and package JAR through SBT tasks. It checks canonical classpath
locations and module attribution, rejects unmanaged JARs, undeclared project
directories, copied or managed substitutes, missing products, both source
representations and repeated origins. Selected JAR bytes must correspond to
exactly one actual UpdateReport origin. Class inventories from both JARs and
actual directories detect overlapping selected or project classes, including
directory entries omitted by a package task. Java module descriptors and
multi-release metadata under `META-INF` do not identify the application's
class owner. The consumer's own Compile class directory remains available to
its inherited configurations.

Successful opted-in Compile and Test operations retain their ordinary
`resolved` and `classpath` rows and add `projectOrigins` when references are
declared. Each origin records build, project, role, mapping, module, observed
class directory and package JAR, and actual participating paths. Compile checks
and records its own dependency classpath independently. Runtime checks and
records its dependency classpath when the normal `Runtime / dependencyClasspath`
task is accessed, after its ordinary Compile products are available. Compile
does not request Runtime, because Runtime can depend on those Compile products.
The Runtime wrapper applies only to explicitly opted-in consumers and permits
the consumer's actual Compile class directory. A rules origin has no
participating application path. The result shape is unchanged for a standalone
consumer without project origin rows.

`CozyDevelopmentArtifactOverlaySpec` specifies scoped participation, exact
source products, isolated rules, resolver provenance and conflicting directory
inventories. `CozyDevelopmentArtifactOverlayIntegrationSpec` supplies a native
envelope to a real multi-project fixture with an external `RootProject`, a
helper without selected modules and a Compile package-JAR substitution. It
specifies normal Compile and Test followed by Runtime access, successful
Compile/Test/Runtime evidence and rejection of mismatched
declarations, missing selected JARs, copied or duplicate source products and
leaking rule products. Executable results, independent review, commit and local
publication remain required for qualification.

Executable specifications must cover schema and value validation as well as
actual producer publication and consumer compilation through the enabled plugin.
They must cover ordinary and explicitly opted-in builds, including a never-published original coordinate, invalid and unavailable inputs,
direct and transitive selection, project setting precedence, scope and consumer
isolation, incomplete and existing publication, cross-module coordinates, JAR
origin and nonpollution of shared local Ivy artifacts. A process exit alone is
not publication or resolution evidence.

## Phase-private CAR producer

The same native `ScopedPublish` operation can select a CAR producer through the
`sbt-cozy.development-car.v1` adapter in the CNCF producer envelope. Use the
existing outer repository and staging fields. The repository is the
`repository` directory of the selected private Cozy warehouse. Staging retains
the admitted input and the execution result. The adapter supplies the canonical
`buildRoot` and `ownerRoot`, the CAR `coordinate` as organization, module and
version, and the absolute `resultFile` in staging.

`smDevelopmentArtifactPublish` dispatches this selection to Cozy's local CAR
publication. The producer must be a Cozy CAR project with the selected SNAPSHOT
coordinate. CAR resolution checks the selected warehouse before the ordinary
build cache and configured repositories, so a producer uses a previously
published dependency in the Phase warehouse even when the ordinary cache
contains that coordinate. The archive
and catalog use Cozy's usual layout in the selected warehouse. A successful
publication writes a `sbt-cozy.development-car-publication.v1` result with the
scope, owner, selection, publication, coordinate, actual archive and byte count.

The workflow owns the Phase decision and admission for the destination and
dependencies. CNCF continues to authorize and execute the typed operation.
Existing JAR selections and ordinary CAR publication keep their existing
dispatch and warehouse configuration.
