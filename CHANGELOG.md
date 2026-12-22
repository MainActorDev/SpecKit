# Changelog

## 0.1.0 (unreleased)

- Swift: `SpecKit`, `SpecKitSwiftUI`, `SpecKitTesting`, copied from Construkt `Sources/Construkt/Core/Runtime`,
  `Sources/ConstruktSwiftUI` and `Sources/ConstruktTesting` at commit `a0695b50` (MIT, same owner), with
  their tests. Changes from the copy: module names; `FeatureStore` left out (it depends on Construkt's
  `Property`/`Signal`); the `Duration` debounce helper also marked `macOS 13.0` so the package builds on macOS.
- Kotlin: a port of the same runtime (`kotlin/`).
- Shared conformance scenarios (`conformance/`), run by both test suites.

Fixes made to Construkt's runtime after `a0695b50` are not in SpecKit unless ported by hand.
