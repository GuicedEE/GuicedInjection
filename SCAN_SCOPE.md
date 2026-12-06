# Module scan inclusions

Guiced scans the named JPMS modules selected by the application and its inclusion providers. Register each module containing classes or resources that Guiced needs to discover.

```java
GuiceApplication.run(() -> {
    IGuiceContext.registerModule(Main.class);
    IGuiceContext.registerModule(OrdersModuleMarker.class);
});
```

A class registration selects its actual module and layer. Code that already owns a resolved module can pass it to `registerModule(Module)`. For boot-layer modules, callers can also pass the exact JPMS name to `registerModule(String)`. A library can contribute names through `IGuiceScanModuleInclusions.includeModules()`. The `GUICEDEE_SCAN_INCLUDE_MODULES` setting accepts comma-separated module names and combines them with those registrations.

With no registrations, a modular launch uses the named JVM entry module. Embedded launchers must select a resolved module explicitly. An unnamed class anchor, an unresolved name, or two visible modules with the same selected name cause startup to fail. Module selection applies to the module path, including resolved automatic modules. Package and resource-path filters refine discovery within those modules.

## Custom layers

Register the owning module or a class in it before injection. `setExcludeParentModules(true)` limits resolution to the registered layers. To resolve classes from metadata in a specific layer, use `ClassLoading.loadClassFromLayer(classInfo, layer)`.

## Migration

Replace JAR filename patterns and file URIs with resolved module names. Remove module and JAR exclusion providers from application configuration. The old scanner interfaces and inclusion/exclusion setters remain deprecated for binary compatibility. Source selection runs automatically. Applications that supply their discovery metadata through `GUICEDEE_DISCOVERY_MODE=spi` can continue to bypass ClassGraph.
