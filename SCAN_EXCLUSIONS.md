# Migrating scan exclusions

Guiced uses named module inclusions for discovery. Register the application and companion modules during bootstrap, contribute their names through `IGuiceScanModuleInclusions`, or set `GUICEDEE_SCAN_INCLUDE_MODULES`. See [Module scan inclusions](SCAN_SCOPE.md) for launch defaults and migration examples.
