# Default scan exclusions

Positive source boundaries now complement these exclusions. See [SCAN_SCOPE.md](SCAN_SCOPE.md) for class-based registration, executing-module mode, custom layers and an explicit broad-discovery override.

Infrastructure exclusions are enabled by default, including after `GuiceConfig.reset()`. They restrict ClassGraph discovery, not runtime class loading, injection, or Java ServiceLoader. Discovered application classes remain available without registering application packages.

The audited list pairs 37 module names with specific artifact IDs: Guice, Guava/failureaccess, ASM, Commons Lang/Math, Log4j/SLF4J, ClassGraph, Jackson core/databind, Vert.x core/logging, and the resolved Netty transport/codec engines. Names were checked against actual Java module descriptors in the resolved 2.5.1 benchmark dependency graph. Versioned JAR patterns require a numeric version prefix, preventing a rule for `guice` from excluding `guice-orders-1.0.jar`, for example.

The former broad list has been replaced. Application-facing GuicedEE modules, annotation API JARs, ORM/validation, REST and extension libraries, database/cloud clients, business libraries and unknown dependencies are retained. Generic `core-*`, `json-*`, `entity-assist-*` and old framework module exclusions are gone. Unknown future/shaded artifacts remain scanned until explicitly audited. Exclusions do not remove JDK modules from runtime images; system modules were already outside the enabled discovery sources.

Audited libraries also supply their own exclusion SPIs. Swagger UI and 20 JWebMP plugins, including Weather Icons, now do this on both JPMS and classpath. Their services, page-configurator annotations and directly accessed resources remain available without scanning the libraries. See the [complete inclusion audit and validation](benchmarks/SCAN_INCLUSION_RESULTS.md). These local rules are custom exclusions, separate from the built-in infrastructure list.

## Overrides

Set overrides before startup using the normal GuicedEE Environment configuration (system properties, environment or dotenv):

| Setting | Behaviour |
|---|---|
| `GUICEDEE_SCAN_DEFAULT_EXCLUSIONS=false` | Disable only the built-in list; custom exclusion SPIs still apply. |
| `GUICEDEE_SCAN_INCLUDE_MODULES=com.google.guice,tools.jackson.databind` | Remove these exact module names from the built-in rejection list. |
| `GUICEDEE_SCAN_INCLUDE_ARTIFACTS=guice,jackson-databind` | Remove these artifact IDs from the built-in JAR rejection list. |

For mixed classpath/module deployments, specify both module names and artifact IDs when restoring a library. These overrides remove default rejection rules; they do not override custom rejection SPIs or an explicit package/module allowlist. Restoring an artifact does not restore similarly prefixed siblings; restore each desired ID explicitly.

Calling `getConfig().setExcludeModulesAndJars(false)` before injection bypasses all module/JAR exclusions, including custom SPIs. Existing package/path restrictions remain independent. `GUICEDEE_SCAN_PACKAGES` remains an optional, stronger application boundary, not a prerequisite for the safe defaults.

Applications intentionally discovering metadata or resources inside an excluded engine should restore it. Tests exercise JPMS discovery, inherited application implementations, private annotation metadata (including Guice annotations from an excluded engine), application JAR/resource preservation, and overrides. Downstream integrations should retain their normal acceptance checks when adopting changed discovery defaults.

See [benchmark evidence](benchmarks/DEFAULT_EXCLUSIONS_RESULTS.md) for measured startup and allocation effects.
