# Preserving the A2A 0.3 SDK in relocated `v0_3` modules: bulk deprecation, relocation inventory, risks

**Sources checked:** Koog `origin/develop` @ `db0285d23` (2026-12-11); merge-base with this branch `16d83270f`. The 0.3 paths
are identical at both (`git diff --stat 16d83270f origin/develop -- a2a agents/agents-features/agents-features-a2a-*` is
empty). Branch `eugenethedev/a2a-1.0` @ `6105b9538`. Kotlin 2.3.10, Gradle 8.14.3, kotlinx.serialization 1.10.0, Dokka
2.2.0, ktlint Gradle plugin 14.2.0 (ktlint 1.5.0). A2A Python SDK `a2a-python` @ `a8e12763` (latest tag v1.4.1).
kotlinx-coroutines 1.10.2 sources. Web: Gradle docs and issues, kotlinx-datetime and Ktor release notes.
Prototypes are in `/tmp/depr-proto` (synthetic API), `/tmp/v03-reloc` (the real 0.3 `a2a-core` and
`a2a-transport-core-jsonrpc`, relocated and annotated), and `/tmp/dupname-proto` (Gradle duplicate project names).
**Confidence:** high for the compiler, Gradle and ktlint behaviour, which was checked in prototypes on the versions this
repo uses. Medium for the effort estimate and for the behaviour of other libraries (taken from their sources and
docs).

---

## Summary and recommendations

### Q1: no single switch deprecates a whole module or package

- Kotlin cannot deprecate a file, a package, or a module:
  - `@file:Deprecated` is a compile error.
  - Opt-in markers can't target files.
  - `@DeprecatedSinceKotlin` is reserved to `kotlin.*`.
- Gradle and Maven metadata can't send a warning to the consumer. Gradle Module Metadata has no deprecation field.
  POM `<relocation>` doesn't fit here and Gradle handles it only partly.
- Every option that produces use-site warnings means **one annotation per top-level public declaration**.
  - That is **~160 declarations in the 9 published 0.3 modules**.
  - A 3-line `awk` script inserts them. On the real relocated code it compiled first time.
  - Add **one compiler flag per 0.3 module** so the 0.3 code itself doesn't print hundreds of warnings.

**Recommendation:** add `@Deprecated(level = WARNING)` to every top-level `public` declaration of the copied modules,
using the script.
- Skip the `InternalA2AApi` opt-in marker. Deprecating it causes a warning that the library build can't suppress.
- Add `-Xwarning-level=DEPRECATION:disabled` to each 0.3 module's `compilerOptions`. This silences 538 warnings in the
  2-module prototype.

What users get:
- Every file that imports a 0.3 class warns, because importing a deprecated class warns.
- Constructors, companion members, nested classes, enum entries, sealed `is` checks, implementing an interface,
  top-level and extension functions, and typealiases all warn.
- Member calls through an instance, inferred types, lambda parameters, and type arguments do not warn. This is fine:
  each user file still gets at least one warning, and the import line is the one users must edit anyway.
- They also get IDE strikethrough, Dokka "deprecated" markers, and `javac` warnings.

**Optional, stronger:** a `@RequiresOptIn(level = WARNING)` marker (`LegacyA2AApi`) on the same declarations instead
of, or as well as, `@Deprecated`.
- It warns on *every* expression that touches a 0.3 type, including members, inferred types, lambdas and type
  arguments.
- Users can silence it per module with `optIn("…LegacyA2AApi")`.
- It costs about 2× more warnings, no strikethrough, and no `javac` warning. `kotlinx.coroutines` uses this pattern
  (`@ObsoleteCoroutinesApi`, sometimes together with `@Deprecated`).

#### Q1 options

| Approach | Warns at user use sites? | Touch points | Cost / caveats |
|---|---|---|---|
| `@file:Deprecated` / package deprecation | **No**: compile error (`not applicable to target 'file'`); Kotlin has no package deprecation | none possible | not available |
| Opt-in marker applied to a file or package | **No**: `Opt-in requirement marker annotation cannot be used on … file` | none possible | not available |
| `@DeprecatedSinceKotlin` | **No**: `cannot be used outside 'kotlin' subpackages` | n/a | stdlib only |
| Compiler flag / compiler plugin that adds deprecation | **No** flag exists. A plugin would need an unsupported K2 API to inject annotations into metadata | custom plugin | not realistic (not prototyped) |
| Gradle Module Metadata, capabilities, variants | **No**: no deprecation concept, nothing printed to consumers | n/a | only blocks or detects conflicts |
| Maven POM `<relocation>` / description "DEPRECATED" | **No**: relocation means "moved coordinates", and Gradle prefers `.module` and handles relocation only partly; a description is documentation only | `Publishing.kt` | documents only |
| Dokka / `Module.md` / docs banner | **No** | `Module.md` ×11, docs | documents only |
| **`@Deprecated(WARNING)` on top-level public declarations (script)** | **Yes**: imports of classes, constructors, `Class.companionMember`, nested classes, enum entries, `is` checks, implementing an interface, top-level and extension functions and properties, typealiases. **Not** on members via an instance, inferred types, lambda parameters, type arguments | ~160 inserted lines (awk) + 1 compiler flag × 11 build files; exclude `InternalA2AApi` | low; IDE strikethrough, `javac` warns, Dokka shows it |
| `@Deprecated` on top-level **and** all members | Yes, plus members via an instance | ~160 + ~280 nested `public` members; needs a parser, since a line-based script can't tell member contexts apart | medium; little extra value |
| **Opt-in marker `@RequiresOptIn(WARNING)` on top-level declarations (script)** | **Yes, everywhere**: also members via an instance, inferred types, lambda parameters, type arguments (`List<T>`, `Box<T>`). No warning on imports | ~160 lines + 1 annotation class + `optIn(...)` × 11 build files | low; ~2× more warnings, no strikethrough, Java users get nothing, users can opt in to silence |
| Both `@Deprecated` and opt-in marker | Yes (union of both) | as above, 2 lines per declaration | most visible, but warnings are duplicated at named uses |

### Naming (Q2)

Use `v0_3`. It matches the A2A Python SDK's own compatibility package `a2a.compat.v0_3`
(`a2a-python/src/a2a/compat/v0_3/README.md:1-3`).

| What | Recommendation |
|---|---|
| Directory | one top-level `a2a-v0_3/` containing all 0.3 modules (also the three feature modules, plus `test-python-a2a-server/` and `test-tck/`). It is easy to delete later, sits outside the `a2a/**` TCK workflow path filter, and stays out of the 1.0 `a2a/CLAUDE.md` / `AGENTS.md` scope |
| Gradle paths | `:a2a-v0_3:a2a-v0_3-core`, `:a2a-v0_3:a2a-v0_3-client`, `:a2a-v0_3:a2a-v0_3-server`, `:a2a-v0_3:a2a-v0_3-test`, `:a2a-v0_3:a2a-v0_3-transport:a2a-v0_3-transport-{core-jsonrpc,server-jsonrpc-http,client-jsonrpc-http}`, `:a2a-v0_3:test-tck:a2a-v0_3-test-server-tck`, `:a2a-v0_3:agents-features-a2a-v0_3-{core,client,server}` |
| Artifact ids (= `project.name`) | `ai.koog:a2a-v0_3-core`, `a2a-v0_3-client`, `a2a-v0_3-server`, `a2a-v0_3-transport-core-jsonrpc`, `a2a-v0_3-transport-server-jsonrpc-http`, `a2a-v0_3-transport-client-jsonrpc-http`, `agents-features-a2a-v0_3-{core,client,server}`. Unpublished: `a2a-v0_3-test`, `a2a-v0_3-test-server-tck`. The version sits right after the product token, like the repo's `koog-spring-ai-v2-*` |
| Packages | insert the segment right after the root: `ai.koog.a2a.X` → `ai.koog.a2a.v0_3.X`, `ai.koog.agents.a2a.X` → `ai.koog.agents.a2a.v0_3.X`. Two `sed` expressions with no overlap; users change only an import prefix |
| Examples | `ai.koog.agents.example.a2a.v0_3.{simplejoke,advancedjoke}`, run tasks `runExampleSimpleJokeAgentServerV0_3` and similar |
| Docs | `docs/docs/a2a/v0_3/{index,a2a-server,a2a-client,a2a-koog-integration}.md` under a "deprecated" admonition |
| Leaf names | **must be unique** (not `:a2a:v0_3:a2a-core`). See the duplicate-name prototype in Q2.6 |

Required follow-ups:
- `ktlint_standard_package-name = disabled` for `a2a-v0_3/**.kt` in `.editorconfig`. Without it, ktlint fails CI on
  `v0_3`; verified below.
- Rename the feature storage keys to `agents-features-a2a-v0_3-{client,server}`, so 0.3 and 1.0 features can be
  installed in the same agent.
- Tag the 0.3 Docker image `test-python-a2a-server-v0_3`.
- Restore the version-catalog entries `mokksy`, `mokksy-a2a` and `ktor-server-cors` that this branch removed.
- Wire names don't change. 0.3 uses content-based polymorphism and explicit `@SerialName`s.

### Q3: effort

- Roughly **1.5–2.5 days**:
  - code and build: 0.5–1 day;
  - examples and docs: 0.5 day;
  - CI and verification: 0.5 day.
- Most of it is mechanical, with `git archive`, `sed` and `awk`.
- Keep the 0.3 unit tests and the Docker test against the Python 0.3 server in the normal `jvmTest` run. They are cheap
  and catch relocation mistakes.
- Make the 0.3 TCK a manual-only workflow, or drop it.
- CI cost: about 11 extra small multiplatform modules, against 93 today. Each compiles for jvm, js, wasmJs, Android,
  and iOS on macOS.

---

## Q1 evidence: bulk deprecation

### 1.1 Language-level facts (Kotlin 2.3.10, K2), checked in `/tmp/depr-proto/neg`

```kotlin
@file:Deprecated("whole file")            // A.kt
@RequiresOptIn(level = RequiresOptIn.Level.WARNING)
@Target(AnnotationTarget.FILE, AnnotationTarget.CLASS) annotation class FileMarker   // Marker.kt
@file:FileMarker                           // B.kt
@Deprecated("x") @DeprecatedSinceKotlin(warningSince = "1.0") class InC             // C.kt
```

```
e: neg/A.kt:1:1 This annotation is not applicable to target 'file' and use-site target '@file'. Applicable targets: class, function, property, annotation class, constructor, setter, getter, typealias
e: neg/C.kt:3:2 'DeprecatedSinceKotlin' annotation cannot be used outside 'kotlin' subpackages.
e: neg/Marker.kt:3:1 Opt-in requirement marker annotation cannot be used on the following code elements: file.
```

So:
- there is no file, package or module deprecation;
- `@Deprecated` targets are class, function, property, annotation class, constructor, getter, setter, typealias;
- `@DeprecatedSinceKotlin` is for the stdlib only.

### 1.2 What `@Deprecated` on top-level declarations covers

Test code: library `lib/src/commonMain/kotlin/lib/v0_3/Deprecated.kt` and consumer
`app/src/commonMain/kotlin/app/Use.kt`, both KMP (jvm + js), consumer code in `commonMain`. Library excerpt:

```kotlin
@Deprecated(MSG) public class DClient(public val url: String) {
    public val name: String = "client"
    public fun send(): DResponse = DResponse("hi")
    public companion object { public fun create(): DClient = DClient("x"); public const val DEFAULT_URL: String = "http://localhost" }
    public class Nested
}
@Deprecated(MSG) public class DResponse(public val text: String)
@Deprecated(MSG) public interface DExecutor { public suspend fun execute(input: DResponse): String }
@Deprecated(MSG) public sealed interface DPart
@Deprecated(MSG) public data class DTextPart(public val text: String) : DPart
@Deprecated(MSG) public enum class DState { A, B }
@Deprecated(MSG) public fun dTopLevel(): Int = 1
@Deprecated(MSG) public fun DResponse.ext(): String = text
@Deprecated(MSG) public val dTopVal: Int = 2
@Deprecated(MSG) public typealias DAlias = DResponse
// NOT deprecated helpers, to isolate behaviour that doesn't name a deprecated symbol:
public fun undeprecatedFactory(): DClient = DClient("y")
public fun undeprecatedParts(): List<DPart> = listOf(DTextPart("t"))
public fun withLambda(block: (DResponse) -> Unit) { block(DResponse("z")) }
public fun undeprecatedGeneric(): List<DResponse> = listOf(DResponse("g"))
```

The result was the same on `compileCommonMainKotlinMetadata`, `compileKotlinJvm` and `compileKotlinJs`:

| Consumer case | Warns? | Compiler output (abridged) |
|---|---|---|
| `import lib.v0_3.DClient` (class, interface, enum, typealias imports) | **yes** | `Use.kt:3:8 'class DClient : Any' is deprecated. …` |
| `import` of a deprecated top-level function or property | no | none |
| `DClient("u")` | yes | `'constructor(url: String): DClient' is deprecated` |
| `DClient.create()`, `DClient.DEFAULT_URL`, `DClient.Nested()` | yes (on the `DClient` qualifier) | `'class DClient : Any' is deprecated` |
| `val c = undeprecatedFactory(); c.send(); c.name` (members via an instance) | **no** | none |
| `undeprecatedFactory().send().text` (inferred deprecated type) | **no** | none |
| `class C : DExecutor { override suspend fun execute(input: DResponse) … }` | yes | interface and parameter type |
| `when (p) { is DTextPart -> … }` | yes | |
| `DState.A`, `dTopLevel()`, `r.ext()`, `dTopVal`, `a: DAlias` | yes | `'fun DResponse.ext(): String' is deprecated` etc. |
| `withLambda { it.text }` (lambda parameter) | **no** | |
| `undeprecatedGeneric().first().text` (type argument) | **no** | |
| `t.copy(...)` on a data class | only where the type is named in the signature | |

Notes:
- **K2 does not suppress warnings inside a deprecated container.**
  - The library's own code warns: `DClient.send(): DResponse` inside the deprecated `DClient`, and `DResponse.ext()`,
    which is itself deprecated.
  - So library-side silencing is needed. Use `-Xwarning-level=DEPRECATION:disabled`; in 2.3.10, `-Xsuppress-warning`
    is deprecated in its favour (`w: Argument "-Xsuppress-warning" is deprecated. Use "-Xwarning-level=DEPRECATION:disabled" instead`).
- **javac sees it.** The `DClient.class` constant pool contains `Lkotlin/Deprecated;` and `Deprecated`, and
  `javac -Xlint:deprecation` prints `J.java:1: warning: [deprecation] DClient in lib.v0_3 has been deprecated`.

### 1.3 What an opt-in marker covers

```kotlin
@RequiresOptIn(message = "A2A 0.3 SDK is deprecated, migrate to ai.koog.a2a (A2A 1.0).", level = RequiresOptIn.Level.WARNING)
@Retention(AnnotationRetention.BINARY)
public annotation class LegacyA2A
@LegacyA2A public class OClient(...) { public fun send(): OResponse …; public companion object { … } }
@LegacyA2A public class OResponse(public val text: String)
@LegacyA2A public interface OExecutor { public fun execute(input: OResponse): String }
// NOT annotated:
public fun undeprecatedOFactory(): OClient
public fun OResponse.oExt(): String
public fun withOLambda(block: (OResponse) -> Unit)
public fun undeprecatedOGeneric(): List<OResponse>
public fun undeprecatedOBox(): Box<OResponse>
```

Every consumer case warned, including:
- an unannotated factory returning a marked type;
- `c.send()` through an instance;
- an unannotated extension on a marked receiver;
- `withOLambda { it.text }`;
- `List<OResponse>` and `Box<OResponse>` type arguments.

Imports do not warn. The output is only the custom message:
`w: UseOptIn.kt:13:62 A2A 0.3 SDK is deprecated, migrate to ai.koog.a2a (A2A 1.0).`

The marker needs `@Target(CLASS, FUNCTION, PROPERTY, TYPEALIAS, CONSTRUCTOR)`. Without `TYPEALIAS` the real 0.3 code
fails: `AgentCard.kt:214:1 This annotation is not applicable to target 'typealias'`. Library-side silencing is
`languageSettings.optIn("…LegacyA2A")`.

### 1.4 Real 0.3 code, relocated and annotated by script (`/tmp/v03-reloc`)

Steps:
1. `git archive origin/develop` of `a2a/a2a-core` and `a2a/a2a-transport/a2a-transport-core-jsonrpc`.
2. Move `ai/koog/a2a/*` → `ai/koog/a2a/v0_3/`.
3. `sed -E 's/ai\.koog\.a2a\./ai.koog.a2a.v0_3./g'`.
4. Run this script:

```bash
# /tmp/add-deprecated.sh: insert @Deprecated before each top-level `public ` declaration in main source sets
MSG='"The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a."'
find "$@" -name '*.kt' -path '*Main/*' | while read -r f; do
  awk -v msg="$MSG" '/^public / { print "@Deprecated(" msg ")" } { print }' "$f" > "$f.tmp" && mv "$f.tmp" "$f"
done
```

Results:
- 91 annotations inserted (core 79 + core-jsonrpc 12). Both modules compiled for jvm and js with no edits by hand.
- Without silencing: **538 warnings**, nearly all inside the library.
- With `-Xwarning-level=DEPRECATION:disabled`: **0 library deprecation warnings**.
- But deprecating the opt-in marker `InternalA2AApi` (which the library opts into through `languageSettings.optIn`)
  prints 4 warnings that this flag doesn't remove:
  `w: Opt-in requirement marker ai.koog.a2a.v0_3.annotations.InternalA2AApi is deprecated. …`.
  **The script must skip `InternalA2AApi`.** It is internal, so deprecating it adds nothing.
- Consumer probe:

  ```kotlin
  import ai.koog.a2a.v0_3.model.Message   // + Role, TextPart, Task
  fun build(): Message = Message(messageId = "1", role = Role.User, parts = listOf(TextPart("hi")))
  fun texts(task: Task): List<String> =
      task.history.orEmpty().flatMap { msg -> msg.parts }.filterIsInstance<TextPart>().map { it.text }
  fun roundTrip(json: String): String { val msg = Json.decodeFromString(Message.serializer(), json); return Json.encodeToString(Message.serializer(), msg) }
  ```

  - `@Deprecated`: **12 warnings per target**: 4 imports; `Message`, constructor, `Role`, `TextPart` constructor;
    `Task`; `TextPart`; `Message.serializer` ×2. `msg.parts` and `task.history` don't warn.
  - Opt-in variant (same script, line `@ai.koog.a2a.v0_3.annotations.LegacyA2AApi`): **25 warnings**. Line 12 alone
    gets 12. No library warnings with `optIn` set.
  - Using the **fully qualified annotation** (`@ai.koog.a2a.v0_3.annotations.LegacyApi`, or
    `@Deprecated(ai.koog.a2a.v0_3.SOME_CONST)`) means the script never has to edit imports. ktlint accepted it.

### 1.5 Counts of top-level `public` declarations (origin/develop, main source sets, `^public ` lines)

| Module | Top-level public | Kinds | Nested public members (not needed) |
|---|---|---|---|
| a2a-core | 79 (incl. `InternalA2AApi`, so 78 to annotate) | 61 class, 11 interface, 2 object, 3 typealias, 2 fun | 184 |
| a2a-client | 4 | 3 class, 1 interface | 16 |
| a2a-server | 24 | 16 class, 6 interface, 1 object, 1 fun | 57 |
| a2a-transport-core-jsonrpc | 12 | 8 class, 2 interface, 2 val | 8 |
| a2a-transport-server-jsonrpc-http | 1 | class | 3 |
| a2a-transport-client-jsonrpc-http | 1 | class | 0 |
| agents-features-a2a-core | 9 | 1 class, 1 typealias, 1 val, 6 (extension) functions | 0 |
| agents-features-a2a-server | 12 | 3 class, 9 functions (node builders, `AIAgentContext.a2aAgentServer()`) | 6 |
| agents-features-a2a-client | 19 | 3 class, 16 functions | 4 |
| **Total (published)** | **161 (160 to annotate)** | | ~278 |
| a2a-test (unpublished, not `explicitApi`) | 0 `public` (1 `abstract class` with no modifier) | | |
| test-server-tck (app) | 0 | | |

Notes:
- There is no `expect`/`actual` in the 0.3 code.
- Users work with classes they import and functions they call by name: node builders, `install(A2AAgentServer)`,
  `A2AClient(...)`, `HttpJSONRPCClientTransport(...)`. So top-level `@Deprecated` gives every user file at least one
  warning.

### 1.6 Tooling options for adding the annotations

- `awk`/`sed`: proven above; about 10 minutes of work.
- KSP: cannot modify existing sources, only generate new files. Not usable.
- OpenRewrite: its Kotlin support (`rewrite-kotlin`) is limited, and the add-annotation recipes target Java. Not worth
  it.
- IntelliJ structural replace: works for Kotlin, but it is interactive and not reproducible.
- A K2 compiler plugin: the stable FIR extension points (`FirStatusTransformerExtension`, declaration generation,
  checkers) can't add annotations to existing declarations' serialized metadata. Not realistic; this is reasoning,
  not prototyped.

### 1.7 Build and publishing side

- **Gradle Module Metadata:**
  - It has no deprecation attribute.
  - Capabilities only declare mutual exclusion. They suit "old and new contain the same classes", which is not the
    case here: the packages differ and the two are meant to coexist.
  - Gradle Maven publishing writes both `.module` and POM. Gradle consumers read `.module` through the POM marker, so
    POM-only features are ignored ([Gradle docs: metadata formats](https://docs.gradle.org/current/userguide/supported_metadata_formats.html)).
- **POM `<relocation>`:**
  - It means "these coordinates moved", and is published as the next version of the *old* coordinates
    ([Gradle: Maven Publish](https://docs.gradle.org/current/userguide/publishing_maven.html)).
  - That doesn't apply: `ai.koog:a2a-core` stays the 1.0 line, and old versions can't be changed.
  - Gradle's relocation support is also partial ([gradle#1256](https://github.com/gradle/gradle/issues/1256)).
- **POM description:** `Publishing.kt:25` sets the same description for every module. A per-module "DEPRECATED"
  description is documentation only.
- **BOM:** Koog has none. No `java-platform` module in `settings.gradle.kts`.
- **Conclusion:** nothing at the build or publishing level warns at compile time.

### 1.8 How other JetBrains libraries do it

- **kotlinx.coroutines** deprecates per declaration, `@Deprecated` with level WARNING → ERROR → HIDDEN; for example
  `channels/Deprecated.kt` has 35 `@Deprecated`. For "will be removed, no replacement yet" it uses an opt-in marker:
  `@ObsoleteCoroutinesApi` is `@RequiresOptIn(level = WARNING)` (`commonMain/Annotations.kt:73-76` in 1.10.2
  sources). `BroadcastChannel` has both `@ObsoleteCoroutinesApi` and `@Deprecated(level = ERROR)`
  (`channels/BroadcastChannel.kt:17-19`).
- **kotlinx-datetime 0.7** moved `Instant`/`Clock` to `kotlin.time`, which is a breaking change. It kept the old
  classes only in a separate compatibility artifact, under a version suffix (`0.7.1-0.6.x-compat`), with per-class
  `@Deprecated(level = WARNING)` (`core/common/src/DeprecatedInstant.kt`). 0.7.1 also added deprecated typealiases
  ([release notes](https://github.com/Kotlin/kotlinx-datetime/releases/tag/v0.7.0),
  [README](https://github.com/Kotlin/kotlinx-datetime)).
- **Ktor 1 → 2** renamed packages and artifacts (`io.ktor.application` → `io.ktor.server.application`, `ktor-auth` →
  `ktor-server-auth`) and did not keep the old packages. It relied on a migration guide and an IntelliJ migration tool
  ([guide](https://ktor.io/docs/migration-to-20x.html), [blog](https://blog.jetbrains.com/ktor/2022/04/11/ktor-2-0-released/)).
- **kotlinx.serialization:** per-declaration `@Deprecated` with `ReplaceWith`. No bulk mechanism (general knowledge,
  not re-checked).
- **Pattern:** nobody deprecates a whole package with one switch. The closest precedent to this plan is the
  kotlinx-datetime compat artifact (old API kept, each declaration `@Deprecated`).

---

## Q2 evidence: relocation inventory

### 2.1 0.3 modules on origin/develop

From `settings.gradle.kts:32-34, 83-90`:

| Gradle path | Packages | Published artifact | Main .kt files/lines | Test .kt files/lines |
|---|---|---|---|---|
| `:a2a:a2a-core` | `ai.koog.a2a.{annotations,consts,exceptions,model,transport,utils}` | `ai.koog:a2a-core` | 19 / 1740 | 3 / 1020 |
| `:a2a:a2a-client` | `ai.koog.a2a.client` | `a2a-client` | 2 / 265 | 2 / 157 (Docker integration test + container) |
| `:a2a:a2a-server` | `ai.koog.a2a.server{,.agent,.exceptions,.messages,.notifications,.session,.tasks,.jsonrpc(test)}` | `a2a-server` | 16 / 1968 | 9 / 1904 + `logback.xml` |
| `:a2a:a2a-test` | `ai.koog.a2a.test` | not published (no `publishToMaven()`) | 2 (Stub + `BaseA2AProtocolTest`, jvmMain) / 464 | – |
| `:a2a:a2a-transport:a2a-transport-core-jsonrpc` | `ai.koog.a2a.transport.jsonrpc{,.model}` | `a2a-transport-core-jsonrpc` | 5 / 527 | 1 / 128 |
| `:a2a:a2a-transport:a2a-transport-server-jsonrpc-http` | `ai.koog.a2a.transport.server.jsonrpc.http` | `a2a-transport-server-jsonrpc-http` | 1 / 273 | 1 / 642 |
| `:a2a:a2a-transport:a2a-transport-client-jsonrpc-http` | `ai.koog.a2a.transport.client.jsonrpc.http` | `a2a-transport-client-jsonrpc-http` | 1 / 99 | 1 / 457 (uses `mokksy-a2a`) |
| `:a2a:test-tck:a2a-test-server-tck` | `ai.koog.a2a.test.tck` | not published (`application`, `mainClass = "ai.koog.a2a.test.tck.MainKt"`) | 2 / 343 + `logback.xml` + `setup_tck.sh`/`run_sut.sh`/`run_tck.sh`/README | – |
| `a2a/test-python-a2a-server` (not Gradle) | Python, `a2a-sdk[http-server]==0.3.22`, `uvicorn==0.35.0` | – | 7 files | – |
| `:agents:agents-features:agents-features-a2a-core` | `ai.koog.agents.a2a.core` | `agents-features-a2a-core` | 3 / 220 | 1 / 241 |
| `:agents:agents-features:agents-features-a2a-server` | `ai.koog.agents.a2a.server.feature` | `agents-features-a2a-server` | 2 / 307 | – |
| `:agents:agents-features:agents-features-a2a-client` | `ai.koog.agents.a2a.client.feature` | `agents-features-a2a-client` | 2 / 424 | – |
| Examples `examples/simple-examples/.../example/a2a/` | `ai.koog.agents.example.a2a.{simplejoke,advancedjoke}` | – | 6 .kt + README / 921 | – |
| Docs `docs/docs/a2a/` | – | – | 4 .md / 1012 (no Knit markers, no imports in snippets) | – |

Totals for the published main code: about 5,800 lines in 51 files. The 0.3 tests are about 5,000 lines.

### 2.2 How coordinates are derived

- `artifactId = project.name`, using the KMP default publications (`-jvm`, `-js`, `-wasm-js`, `-android`, `-ios*`
  suffixes).
- `group = rootProject.group = ai.koog` (`build.gradle.kts:89`, `gradle.properties` `group=ai.koog`).
- Version gets `-beta` when `isBeta` (`build.gradle.kts:91-101`). All 0.3 modules set `isBeta = true`, so the
  ABI-validation tasks are disabled for them (`ai.kotlin.multiplatform.gradle.kts:216-223`).
- POM name = `project.name` (`Publishing.kt:24`).
- Other values that derive from `project.name`, and so must be unique:
  - JAR `Automatic-Module-Name = project.name.replace("-", ".") + ".jvm"` (`JvmConfig.kt:15`). `a2a-v0_3-core` gives
    `a2a.v0_3.core.jvm`, which is valid. A digit-first segment such as `a2a-0.3-core` would be **invalid** for JPMS.
  - Android `namespace = "ai.koog." + project.name.replace('-', '.')` (`ai.kotlin.multiplatform.gradle.kts:159`).
    `a2a-v0_3-core` gives `ai.koog.a2a.v0_3.core`, which matches the Kotlin package.
  - KLIB `unique_name = <group>:<project.name>` (prototype manifest: `unique_name=depr-proto\:lib`).
  - Kotlin/JS npm name `<root>-<project.name>`.
- All 0.3 modules except a2a-test and the TCK app call `publishToMaven()`.

### 2.3 Aggregates and other dependents on develop

- Excluded from the aggregates: **`koog-agents/build.gradle.kts:25-36` and `koog-agents-additions/build.gradle.kts:26-37`**.
  Both builds `require` every subproject with a build file to be listed in `included` or `excluded`
  (`koog-agents/build.gradle.kts:152-156`). **The new 0.3 paths must be added to `excluded` in both, or the build
  fails.**
- `docs/build.gradle.kts:41-46` has `implementation` on the 6 `a2a/*` library modules. It doesn't depend on them for
  Knit: no A2A docs snippet is Knit-compiled. The 0.3 copy needs no docs-module dependency.
- `docs/mkdocs.yml`:
  - navigation: lines 64-68;
  - redirects: lines 159-162;
  - llms descriptions: lines 220-224.
- Other docs and metadata mentions:
  - `docs/docs/index.md:172` and `docs/docs/examples.md:33`;
  - module tables in `VERSIONING.md:128-139` and `docs/docs/module-versioning.md:127-138`;
  - commit scope `a2a` in `CONTRIBUTING.md:58` and `.github/workflows/conventional-prs.yml:36`.
- `examples/simple-examples/build.gradle.kts`:
  - dependencies by coordinates `ai.koog:agents-features-a2a-server|client` and `a2a-transport-*-jsonrpc-http`
    (lines 27-33), resolved through `includeBuild("../../.")` substitution;
  - run tasks at lines 151-156.
- Root `build.gradle.kts`:
  - develop has no A2A modules in the aggregated Dokka. **This branch added** `dokka(project(":a2a:…"))` ×6 at
    `build.gradle.kts:245-250`;
  - `listModules` treats ":a2a-test" as a test module (a stale path).
- Convention plugins filter `ai.koog.a2a.annotations.InternalA2AApi` from ABI dumps
  (`ai.kotlin.multiplatform.gradle.kts:36`, `ai.kotlin.jvm.gradle.kts:23`).
- CI:
  - `.github/workflows/checks.yml` runs `assemble ktlintCheck` (l.71), `checkLegacyAbi` (l.74), and `jvmTest` on all
    modules (l.148/157). The 0.3 Docker test is gated by `DockerAvailableCondition`;
    `StressA2AServerJsonRpcIntegrationTest` is `@Disabled`.
  - `.github/workflows/a2a-tck-test.yml` triggers on `a2a/**`, builds `:a2a:test-tck:a2a-test-server-tck`, and runs
    the TCK pinned in `setup_tck.sh` at `b03fefcae9767dad0e978e11573192f74252dfe3` ("A2A version 0.3.x").

### 2.4 What clashes with the 1.0 code on this branch

Everything is reused as-is, so the 0.3 copy must rename all of it:

| Item | 1.0 on branch | Clash | 0.3 rename |
|---|---|---|---|
| Gradle paths | same 11 paths (`settings.gradle.kts:32-34, 83-90`) | yes | `:a2a-v0_3:…` |
| `project.name` / artifact ids / klib `unique_name` / Android namespace / Automatic-Module-Name | same | yes | `a2a-v0_3-*`, `agents-features-a2a-v0_3-*` |
| Packages | `ai.koog.a2a.{annotations,client,consts,exceptions,model,server.*,transport.*,test,test.tck}` and `ai.koog.agents.a2a.{core,client.feature,server.feature}` (plus new `ai.koog.a2a`, `.serialization`, `.validation`, `.server.turn`) | every 0.3 package exists in 1.0 | `ai.koog.a2a.v0_3.*`, `ai.koog.agents.a2a.v0_3.*` |
| `Module.md` headers (`# Module a2a-core` …) | same | yes; Dokka matches the header to the module name | `# Module a2a-v0_3-core` … |
| `InternalA2AApi` | `ai.koog.a2a.annotations.InternalA2AApi` | yes | `ai.koog.a2a.v0_3.annotations.InternalA2AApi`; add to the ABI filters (optional while `isBeta`) |
| Feature storage keys | `createStorageKey("agents-features-a2a-client"/"-server")`; `AIAgentStorageKey` equality is **by name only** (`agents-core/.../AIAgentStorage.kt:23-31`) | yes, if both features are installed in one agent | `agents-features-a2a-v0_3-client/server` |
| Message metadata key `MESSAGE_A2A_METADATA_KEY = "a2a_metadata"` | same, **same `MessageA2AMetadata` shape** (no diff) | harmless | keep; it is a persisted name |
| Docker image | `ImageFromDockerfile("test-python-a2a-server:latest")` (`TestA2AServerContainer.kt:24`, a2a-sdk 1.3.0) | yes; same tag, `withReuse(true)` | `test-python-a2a-server-v0_3:latest` and `Path("../test-python-a2a-server")` for the new layout |
| TCK checkout | `a2a/test-tck/a2a-tck` pinned at `d4d6fae` (1.0) | yes, same directory | own `a2a-v0_3/test-tck/a2a-tck` at `b03fefc` |
| Catalog entries | branch **removed** `mokksy`, `mokksy-a2a`, `ktor-server-cors` (`libs.versions.toml` diff vs merge-base) | 0.3 needs them: `HttpJSONRPCClientTransportTest` and the server transport's `implementation(libs.ktor.server.cors)` | restore them |
| Examples / docs paths | same packages and files | yes | `…example.a2a.v0_3.*`, `docs/docs/a2a/v0_3/` |

### 2.5 Serialization: wire names don't change on relocation

- All 0.3 polymorphic types use `JsonContentPolymorphicSerializer`, selected from the JSON content:
  `SecurityScheme`, `Part`, `File`, `Event`, `CommunicationEvent`, `TaskEvent`
  (`a2a-core/.../model/Serialization.kt:10-92`), and `JSONRPCMessage`, `JSONRPCResponse`
  (`a2a-transport-core-jsonrpc/.../model/Serialization.kt:18,33`).
- Discriminators are explicit `@EncodeDefault val kind = "text"` properties (`Parts.kt:28-34`).
- Enums use explicit `@SerialName`s (`Message.kt:13-16`, `Task.kt:59-107`, `AgentCard.kt:254-274,474`).
- `RequestId` uses a hand-written descriptor named `"RequestId"` (`transport/Serialization.kt:16`).
- The only `@Serializable sealed interface` with the default (FQ-class-name) polymorphic serializer is `OAuthFlow`
  (`AgentCard.kt:334-335`). It is never serialized through the interface: `OAuthFlows` has concretely typed fields
  (`AgentCard.kt:325-328`). So no wire name depends on an FQ name.
- Descriptor `serialName`s (FQ by default) do change. That is visible only to code that inspects descriptors.
- There is no reflection, `ServiceLoader`, `META-INF` service or `Class.forName` use in the 0.3 code. The only
  resources are two `logback.xml` files.

### 2.6 Pitfalls checked in prototypes

- **Duplicate leaf names:** `/tmp/dupname-proto`, with `:a2a:core` and `:a2a:v0_3:core`, both in group `ai.koog`.
  - Gradle 8.14.3 silently resolves one onto the other:
    `\--- project :a2a:v0_3:core -> project :a2a:core`.
  - Compiling against `p2.B` then fails: `error: package p2 does not exist`.
  - The same coordinates also break `includeBuild` substitution in `examples/` and collide on klib `unique_name`,
    Android namespace and JS module name. **So nested paths like `:a2a:v0_3:a2a-core` are not an option unless the
    leaf names differ.**
- **ktlint:** ktlint 1.5.0's `standard:package-name` is enabled in the repo `.editorconfig` (not in its disabled
  list).
  - It fails on `v0_3`: `…/a2a/v0_3/model/Message.kt:1:9 Package name must not contain underscore (cannot be auto-corrected)`.
    That was 20/20 files of a2a-core, and the rule's regex is `[a-z_][a-zA-Z\d_]*(\.[a-z_][a-zA-Z\d_]*)*`.
  - Adding `[a2a-v0_3/**.kt]` / `ktlint_standard_package-name = disabled` to `.editorconfig` made it pass. It also
    accepted fully qualified annotation lines.
  - The alternative `v03` passes ktlint without an override, but is less clear and differs from the Python SDK.
- **`v0_3` in Kotlin/Java:**
  - It is a legal identifier.
  - The Kotlin coding conventions discourage underscores in packages. Precedents include the Python SDK's
    `a2a.compat.v0_3` and the proto's `lf.a2a.v1`.
  - npm package names allow `_`.
- **Package relocation sed:** `ai\.koog\.a2a\.` and `ai\.koog\.agents\.a2a\.` do not overlap.
  - Also run the sed over KDoc links (`[ai.koog.a2a.exceptions]`), the TCK `mainClass`, `Module.md` files, and the
    README in examples.
  - The `agents-features` code imports Koog core (`agents-core` feature API, `prompt.message`, `agents.lock`). On
    this branch only `agents-utils` locks changed, and only in behaviour (`KeyedMutex`/`RWLock` cancellation fixes),
    so the API is compatible.
- **Split packages:** no issue. The packages are distinct, and `checkSplitPackages` covers only `:agents:`,
  `:embeddings:`, `:prompt:`… (`build.gradle.kts:427-433`).
- **Binary-compatibility validator:** Kotlin's built-in `abiValidation`, disabled for `isBeta` modules. No `.api`
  files for A2A.
- **Dokka:** the `Module.md` header must match the new module name. Decide whether to add the 0.3 modules to the
  root `dokka(...)` list. Deprecation shows up in Dokka automatically with `@Deprecated`.

---

## Q3: risks, effort, order

### Order

1. **Decide** the names (above), the deprecation approach, and how long 0.3 stays.
2. **Version catalog:** restore `mokksy = "0.5.1"`, `mokksy-a2a`, `ktor-server-cors`, or drop the mokksy-based test.
3. **Copy:**
   - `git archive origin/develop a2a/{a2a-core,a2a-client,a2a-server,a2a-test,a2a-transport,test-tck,test-python-a2a-server} agents/agents-features/agents-features-a2a-{core,client,server}`
     into `a2a-v0_3/`.
   - Exclude the `a2a-tck` clone and `build/` directories.
   - Rename the directories to the new leaf names.
4. **Relocate:**
   - Move the source dirs to `…/a2a/v0_3/` and `…/agents/a2a/v0_3/`.
   - Run the two `sed` expressions.
   - Update `project(":…")` references in the 11 build files, `settings.gradle.kts`, `Module.md` headers, storage
     keys, Docker tag and paths, TCK scripts, and `mainClass`.
5. **Deprecate:** run the awk script, skipping `InternalA2AApi`. Add `-Xwarning-level=DEPRECATION:disabled` (or
   `optIn` for the marker variant) to each 0.3 module. Optionally set a deprecation message in `Module.md` and the POM
   description.
6. **Wire into the build:**
   - add the new paths to `excluded` in `koog-agents` and `koog-agents-additions`;
   - `.editorconfig` ktlint override;
   - ABI filter for the new `InternalA2AApi` (optional);
   - Dokka list (optional).
7. **Examples:** copy to `…example.a2a.v0_3.*`, add the `ai.koog:*-v0_3-*` dependencies and `*V0_3` run tasks.
8. **Docs:**
   - Copy to `docs/docs/a2a/v0_3/` with a deprecation banner.
   - Add a mkdocs nav entry ("A2A 0.3 (deprecated)").
   - Change the coordinates to `ai.koog:a2a-v0_3-*`.
   - Add an "import `ai.koog.a2a.v0_3.*`" note: the existing snippets have no imports.
   - Update the module-versioning tables.
9. **Verify:**
   - `assemble ktlintCheck`;
   - `:a2a-v0_3:…:jvmTest` (Docker test included);
   - `jsTest`;
   - `checkSplitPackages`;
   - `publishToMavenLocal`, checking that the artifact ids, `-beta` versions and klib `unique_name`s are distinct.
   - Compile one probe that uses both 0.3 and 1.0 in the same module, to confirm they coexist.

### Effort

About 1.5–2.5 developer-days in total:
- Steps 2–6: about 0.5–1 day. The relocation was proven mechanical on core and core-jsonrpc in under an hour.
- Examples and docs: about 0.5 day.
- CI and verification: about 0.5 day.

The main risk is a missed cross-reference: a build path, the relative Docker path, the TCK script dir, or `Module.md`.
Compiling and running the tests catches all of these.

### Tests and CI

- **0.3 unit tests:** keep them in `jvmTest`/`jsTest`. They are fast (~5k lines) and guard the relocation.
- **0.3 Docker integration test** against Python `a2a-sdk==0.3.22`: keep it.
  - It needs the distinct image tag.
  - It is skipped without Docker.
  - The first image build adds about 1–2 minutes on CI (estimate). 1.0 builds its own image too.
- **0.3 TCK:** low value for frozen code.
  - The workflow is currently disabled on this branch (`a2a-tck-test.yml:22`, `if: false`).
  - Recommendation: a separate `workflow_dispatch`-only workflow for `a2a-v0_3/test-tck`, or none.
  - Don't share the `a2a/**` trigger or the `a2a-tck` directory with 1.0.
- **Build time:**
  - About 13 new projects (11 published plus test and TCK) against 93 `include`s today.
  - The A2A code is small, but each multiplatform module compiles for jvm, js, wasmJs and Android (iOS on macOS),
    because the convention plugin adds all targets (`ai.kotlin.multiplatform.gradle.kts:44-80`).
  - Expect a low single-digit-percent increase in `assemble` and `jvmTest` time. This is an estimate, not measured.
- **Removal later:** delete `a2a-v0_3/`, the `.editorconfig` section, the `settings`/`excluded` lines, `docs/docs/a2a/v0_3/`,
  the example package, and the catalog entries if unused.

---

## Discrepancies

None between sources. One trap for the plan:
- Deprecating the `InternalA2AApi` opt-in marker produces a warning that `-Xwarning-level=DEPRECATION:disabled` does
  not silence. It comes from the `-opt-in` compiler argument.
- So leave the marker undeprecated.

## Open questions

- How long is 0.3 kept? This decides between `WARNING` only and a later `ERROR`. Raising the level is a re-run of the
  script, because `level` must be a literal enum entry.
- Should the 0.3 modules appear in the aggregated Dokka site? This branch already added the 1.0 modules at
  `build.gradle.kts:245-250`.
- Directory placement of the feature modules: everything under `a2a-v0_3/` (recommended) or under
  `agents/agents-features/agents-features-a2a-v0_3-*`.
- Whether `examples/simple-examples` runs ktlint. If it does, it needs the same `package-name` override for
  `example/a2a/v0_3`. Not checked.
