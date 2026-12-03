# Application modules and ClassGraph 6

GuicedEE resolves ClassGraph **6.0.2**. This review used its tagged source and current upstream documentation; no dependency upgrade or JAR packaging change was needed.

ClassGraph now separates the choice of scan sources from metadata filters. Naming a module layer selects a collection of resolved modules; it does not select just the application's module. `enableNonSystemModules()` enables non-system modules in those layers, and `acceptModules(...)` narrows them. Classpath discovery is separate: a module acceptance list does not filter unrelated classpath directories and JARs. See [upstream scan-source documentation](https://github.com/classgraph/classgraph#what-gets-scanned) and the [6.0.2 API source](https://github.com/classgraph/classgraph/blob/classgraph-6.0.2/classgraph/src/main/java/io/github/classgraph/ClassGraph.java).

## Recommended registration

```java
GuiceApplication.run(() -> {
    IGuiceContext.registerModule(Main.class);
    // Include companion modules when their annotations/resources/hierarchies are needed:
    IGuiceContext.registerModule(OrdersModuleMarker.class);
});
```

The class-based registration retains the actual module/layer on JPMS, or the class's exact code-source JAR/directory on the classpath. It does not initialize the supplied class. Existing `registerModule("my.application")` and `IGuiceScanModuleInclusions` providers remain supported. On the classpath, module names are matched against descriptors/automatic module names instead of accepting every classpath element. This may inspect descriptors in other entries, but it does not scan their classfiles. Prefer class anchors to avoid that lookup and to identify custom loaders precisely.

`IGuiceScanJarInclusions` remains available for explicit classpath JAR patterns; named modules use module names or class anchors. Typed classpath roots, declared module names and JAR inclusions are combined. A location filter also covers manifest-expanded entries, so a selected JAR does not implicitly admit everything on its manifest `Class-Path`. Existing package/path restrictions and safe exclusions still apply after source selection.

Legacy classpath entries without a usable module descriptor/automatic name do not match module-name inclusions. They can still be selected by a class anchor or JAR pattern; an unrelated non-modular entry does not abort application discovery.

## Scope modes

| `GUICEDEE_SCAN_SCOPE` | Behavior |
| --- | --- |
| `registered` (default) | When module/JAR inclusion is enabled, scan registered application roots plus inclusion-SPI contributions. With no enabled/populated boundary, preserve broad discovery for compatibility. |
| `application` | Add the JVM's executing named module (`jdk.module.main`) and inclusion-SPI contributions. Classpath/embedded launches must supply `registerModule(Main.class)`; the runtime does not guess an entry point from a stack frame. |
| `all` | Restore detected classpath/non-system module sources, plus explicit roots/layers, ignoring positive module/JAR inclusion lists. Safe exclusions and package/path filters still apply. |

`GUICEDEE_DISCOVERY_MODE=spi` still takes precedence and bypasses scanning entirely. `GUICEDEE_SCAN_SCOPE` controls the boundary when a scan is used. Scan worker behavior and `GUICEDEE_SCAN_THREADS` overrides are unchanged by this work; upstream 6.0.2's no-argument `scan()` uses eight workers, while GuicedEE's existing parallel path supplies its configured count. See the [6.0.2 release notes](https://github.com/classgraph/classgraph/releases/tag/classgraph-6.0.2).

The executing module is sufficient for a self-contained application. It is not a universal safe default: companion modules may contain JPA entities, REST resources, package configuration, UI components, superclass metadata or resources. Optional implementations that are still found through annotations/class queries also need registration or a scan inclusion. Runtime `requires` dependencies are not automatically reasons to scan every class. Named-module scans can look up unscanned ancestor metadata; classpath boundaries should explicitly include companion sources needed for complete hierarchy queries. The regression tests cover both cases.

For that reason, automatic executing-module selection is explicit. Applications already using module registration get tighter boundaries by default; applications without a declared boundary retain discovery rather than silently losing companion metadata. An explicit boundary that matches no sources now fails startup instead of leaving an unusable scan result and proceeding toward readiness.

## Custom module layers

Register a class from the application's layer before injection. `setExcludeParentModules(true)` makes ClassGraph ignore parent layers; it does not exclude dependencies residing in the same layer. Module acceptance still provides that second filter.

ClassGraph 6 no longer retains the owning module layer/classloader. `ClassLoading` now resolves metadata through registered application layers before using boot-layer modules. Code owning an independent scan can use:

```java
Class<?> type = ClassLoading.loadClassFromLayer(classInfo, applicationLayer);
```

Classpath class roots also supply their owning loader; the loaded class's code source must match the scanned source. The explicit overload `loadClass(classInfo, applicationClassLoader)` remains available. Existing thread-context loaders still work for named layers when the resolved class is verified to belong to the metadata's module reference. Class loading does not initialize discovered classes. A classpath-derived module name is not treated as proof that the class belongs to a boot-layer module of the same name.

Independent plugin namespaces must have separate scans. ClassGraph's graph is keyed by class name, so one combined result cannot represent distinct definitions of the same class in separate loaders. Registered layers with duplicate selected module names, or the same classpath source owned by different loaders, are rejected. Ambiguous default class loading requires an explicit layer/loader. The runtime drops registered class roots on terminal shutdown. See [upstream namespace guidance](https://github.com/classgraph/classgraph#independent-classloader-namespaces).

## Inclusion audit

The functional audit on 2026-11-14 checked all **165 production module descriptors** and every inclusion-provider source, including unused sources. Its [reviewed policy](benchmarks/scan-inclusion-policy.json) covers 64 module owners: 40 retain justified inclusions, three providers return no inclusions, and 21 libraries are excluded (Weather Icons plus 20 further removals). Each retained inclusion records its actual consumer and representative required source files.

An inclusion must be justified by a consumer that actually searches that module for classes, annotations or resources. Runtime dependencies, exported classes and SPI providers alone do not justify scanning. The excluded libraries retain their runtime services through SPI; page-configurator annotation metadata is collected from provider types without instantiating them. FullCalendar retains its required inclusion and no longer contradicts it with a self-exclusion. The obsolete DataTables exclusion of an unrelated D3 module is also removed.

`python benchmarks/audit-scan-inclusions.py` checks new/changed inclusion registrations, JPMS/classpath parity, retained source examples and newly added scan-dependent metadata/resources in excluded modules. This is a source guard, not a substitute for functional review. [Runtime validation](benchmarks/SCAN_INCLUSION_RESULTS.md) exercises all excluded modules together, retained application/companion discovery and the exclusion override on both launch paths. Explicit application registrations in executable examples and the Java Generator bootstraps remain intact.

The original name audit and [startup/metadata benchmark evidence](benchmarks/MODULE_SCOPE_RESULTS.md) remain in `benchmarks/results/module-scope-2026-11-13`; those historical timings do not measure the subsequent functional audit.
