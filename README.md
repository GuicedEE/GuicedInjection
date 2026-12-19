# Guiced Inject

[![Build](https://github.com/GuicedEE/GuicedInjection/actions/workflows/maven-publish.yml/badge.svg)](https://github.com/GuicedEE/GuicedInjection/actions/workflows/maven-publish.yml)
[![Maven Central](https://img.shields.io/maven-central/v/com.guicedee/inject)](https://github.com/GuicedEE/GuicedInjection)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue)](https://www.apache.org/licenses/LICENSE-2.0)

![Java 25+](https://img.shields.io/badge/Java-25%2B-green)
![Guice 7](https://img.shields.io/badge/Guice-7%2B-green)
![Vert.X 5](https://img.shields.io/badge/Vert.x-5%2B-green)

The **runtime engine** for [Guiced](https://github.com/GuicedEE).
This is the library you add to your application — it wires together the [Client SPI](https://github.com/GuicedEE/Client), performs classpath scanning, creates the Guice injector, and manages the full startup/shutdown lifecycle.

Built on [Google Guice](https://github.com/google/guice) · JPMS module `com.guicedee.guicedinjection` · Java 25+

JSON is opt-in: core has no Jackson runtime dependency. Add `com.guicedee.representations:json-representation` to activate its providers through SPI. See [activation and migration](../client/JSON_OPT_IN.md), including the relocated `ObjectBinderKeys` API.

## 📦 Installation

```xml
<dependency>
  <groupId>com.guicedee</groupId>
  <artifactId>inject</artifactId>
</dependency>
```

<details>
<summary>Gradle (Kotlin DSL)</summary>

```kotlin
implementation("com.guicedee:inject:2.7.0")
```
</details>

## 🚀 Quick Start

```java
// Register your module for classpath scanning
IGuiceContext.registerModuleForScanning.add("my.app");

// Bootstrap — scanning, SPI discovery, injector creation, lifecycle hooks
IGuiceContext.instance();

// Grab any managed instance
MyService svc = IGuiceContext.get(MyService.class);
```

Provide a Guice module via JPMS + ServiceLoader:

```java
public class AppModule extends AbstractModule
        implements IGuiceModule<AppModule> {

    @Override
    protected void configure() {
        bind(Greeter.class).to(DefaultGreeter.class);
    }
}
```

```java
module my.app {
    requires com.guicedee.guicedinjection;

    provides com.guicedee.client.services.lifecycle.IGuiceModule
        with my.app.AppModule;
}
```

## 📝 Logging — `@InjectLogger`

Inject a named Log4j2 logger into any Guice-managed class — no boilerplate, no static fields:

```java
public class OrderService {

    @InjectLogger("orders")
    Logger log;

    public void place(Order order) {
        log.info("Placed order {}", order.id());
    }
}
```

| Attribute | Default | Purpose |
|---|---|---|
| `value` | declaring class name | Logger name |
| `level` | *(none)* | Optional level hint |
| `rollingFileName` | *(none)* | File name hint for rolling appenders |
| `fileName` | *(none)* | File name hint for file appenders |

The `Log4JTypeListener` and `Log4JMembersInjector` handle the wiring — they're registered automatically by `ContextBinderGuice`.

### Programmatic logging with `LogUtils`

For setup outside of injection (e.g. `main()` or pre-startup hooks):

```java
// ANSI-highlighted console (local dev)
LogUtils.addHighlightedConsoleLogger();

// Plain console at a specific level
LogUtils.addConsoleLogger(Level.INFO);

// Rolling file logger (100 MB / daily rollover)
LogUtils.addFileRollingLogger("my-app", "logs");

// Isolated logger with its own file
Logger auditLog = LogUtils.getSpecificRollingLogger(
    "audit", "logs/audit", null, false
);
```

> When the `CLOUD` environment variable is set, all layouts automatically switch to compact JSON for log aggregator ingestion.

Cloud JSON uses Log4j JSON Template Layout (`JsonLayout.json`), without Jackson.
The shared client dependency supplies the template layout module. `mvn verify` runs a fresh-JVM
regression against the packaged Inject JAR with `CLOUD=true` and Jackson 2 and 3 absent, checking
startup plus INFO/WARN JSON output and exception serialization.

## ⚙️ Job Service

`JobService` manages named virtual-thread executor pools with graceful shutdown:

```java
JobService jobs = JobService.INSTANCE;

// Register and submit work
jobs.registerJob("import", 100);
jobs.addJob("import", () -> processFile(file));

// Scheduled polling
jobs.registerPollingJob("heartbeat", () -> ping(), 0, 30, TimeUnit.SECONDS);
```

All pools are shut down automatically via `IGuicePreDestroy` when the context tears down.

## 🔍 Classpath Scanner Configuration

`GuiceContext` uses [ClassGraph 6.0.2](https://github.com/classgraph/classgraph/releases/tag/classgraph-6.0.2), requiring Java 25 or newer. See [application scan boundaries and module layers](SCAN_SCOPE.md) for registration and launch defaults.

Core/Vert.x applications can opt into `GUICEDEE_DISCOVERY_MODE=spi` with complete `IGuiceDiscovery` registrations from `client`. This bypasses ClassGraph even when a legacy configurator enables scan flags. Scanning remains the compatibility default; raw scan consumers must be adapted before opting in. See `client/SPI_DISCOVERY.md` in the sibling module and [the measured comparison](benchmarks/SPI_DISCOVERY_RESULTS.md).
The scanner selects the included named modules. `GuiceConfig` controls metadata collection. Its
visibility options enable the metadata they require. Package configuration reads directly declared annotations, while
implementation and subclass discovery uses the transitive `getAll...` queries.

ClassGraph 6 does not load classes. Use `com.guicedee.client.utils.ClassLoading.loadClass(classInfo)` to resolve a boot-layer
module or the thread context classloader without running static initializers. For a custom classloader or module layer, pass
the application-owned loader to `ClassLoading.loadClass(classInfo, loader)`. Keep that loader alive while using the discovered
classes. Metadata queries should use class names directly when no runtime `Class` is needed.

This is a source and binary API migration: rebuild libraries that expose or consume ClassGraph types together. The scanning
artifact brings `classgraph-classpath`, `classgraph-vfs` and `classgraph-base` transitively, with their own JPMS modules.
See the [upstream porting guide](https://github.com/classgraph/classgraph/wiki/Porting-ClassGraph-4.x-code-to-ClassGraph-6.x)
for the renamed metadata APIs and behavior changes.
Control the scan scope with SPI interfaces — implement and register via `ServiceLoader` / JPMS `provides`:

### Module inclusions

When a registered `IGuiceScanModuleInclusions` provider includes your application module, start with `GuiceApplication.run()` (available from 2.8.0-SNAPSHOT). Use `GuiceApplication.run(Main.class)` to apply annotation defaults and include the module containing `Main`. Use `GuiceApplication.run(Runnable)` for additional preparation before injection.

```java
public class OrdersModuleInclusions implements IGuiceScanModuleInclusions<OrdersModuleInclusions> {
    @Override
    public Set<String> includeModules() {
        return Set.of("com.example.orders");
    }
}
```

### Package & path filtering

| SPI Interface | Method | Purpose |
|---|---|---|
| `IPackageContentsScanner` | `searchFor()` | Packages to **include** |
| `IPackageRejectListScanner` | `exclude()` | Packages to **exclude** |
| `IPathContentsScanner` | `searchFor()` | Resource paths to **include** |
| `IPathContentsRejectListScanner` | `searchFor()` | Resource paths to **exclude** |

### File content scanners

These fire during the ClassGraph scan and let you process matched resources inline:

| SPI Interface | Method | Match by |
|---|---|---|
| `IFileContentsScanner` | `onMatch()` | Exact file name |
| `IFileContentsPatternScanner` | `onMatch()` | Regex pattern |

```java
public class ChangelogScanner implements IFileContentsScanner {

    @Override
    public Map<String, ResourceList.ByteArrayConsumer> onMatch() {
        return Map.of("changelog.xml", (resource, bytes) -> {
            // process matched resource
        });
    }
}
```

### `GuiceConfig` options

| Setter | Default | Effect |
|---|---|---|
| `setFieldScanning(true)` | `false` | Enable field-level scanning |
| `setAnnotationScanning(true)` | `false` | Enable annotation scanning |
| `setMethodInfo(true)` | `false` | Include method metadata |
| `setIgnoreFieldVisibility(true)` | `false` | Scan non-public fields |
| `setIncludePackages(true)` | `false` | Whitelist-only package scanning |
| `setVerbose(true)` | `false` | Verbose ClassGraph output |

Configure via an `IGuiceConfigurator` SPI implementation.

## 🔄 Lifecycle

```
IGuicePreStartup  →  ClassGraph scan  →  Injector created  →  IGuicePostStartup
                                                                        ↓
                                                               IGuicePreDestroy (shutdown)
```

| Hook | Purpose |
|---|---|
| `IGuicePreStartup` | Runs before scanning and injector creation |
| `IGuicePostStartup` | Runs after the injector is ready |
| `IGuicePreDestroy` | Cleanup on shutdown (e.g. `JobService`) |
| `IGuiceConfigurator` | Configures `GuiceConfig` before scanning |
| `Log4JConfigurator` | Customizes Log4j2 appenders/patterns at startup |

`GuiceContext.destroy()` runs pre-destroy hooks once per injector lifecycle. Cleanup hooks can resolve dependencies from the outgoing injector. Repeated shutdown calls are idempotent, and concurrent shutdown callers wait for cleanup.

After `destroy()` returns, call `inject()` on the same context to start a fresh injector and recreate Guice-scoped singletons. Await `getLoadingFinished()` after each start. Ordinary `IGuiceContext.get(...)` lookups on a stopped context require an explicit restart. Shutdown clears scan roots and resets scan options, so reapply any per-run scan setup before restarting. Startup rollback follows the same cleanup path.


## 🗺️ Module Graph

```mermaid
flowchart LR
    com_guicedee_guicedinjection["com.guicedee.guicedinjection"]
    com_guicedee_guicedinjection --> com_guicedee_client["com.guicedee.client<br/>SPI contracts"]
    com_guicedee_guicedinjection --> com_guicedee_vertx["com.guicedee.vertx<br/>Vert.x integration"]
    com_guicedee_guicedinjection --> org_apache_commons_lang3["org.apache.commons.lang3"]
```

## 🧩 JPMS

Module name: **`com.guicedee.guicedinjection`**

The module declares `uses` for its scanner and lifecycle SPIs and supplies the Guice context provider and JRT URL handling.

In non-JPMS environments, `META-INF/services` discovery still works.

MicroProfile Config is opt-in: core does not depend on `config-core`, SmallRye Config or the MicroProfile Config API. Applications that need it add `com.guicedee:config` (JPMS: `requires com.guicedee.microprofile.config;`). That integration supplies its own configurator, pre-startup and Guice module through the existing client SPIs. Core's lightweight `Environment` resolver remains available without it.

## 🤝 Contributing

Issues and pull requests are welcome.

## 📄 License

[Apache 2.0](https://www.apache.org/licenses/LICENSE-2.0)

## Snapshot verification

Pushes to master require Maven verification before snapshot publication.
Check the Actions summary for separate SonarCloud scanner failures and the
upload log for the timestamped snapshot. PR and release checks remain blocking.
