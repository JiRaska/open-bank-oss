- **2026-12-02** — `initialize` no longer advertises a capability the dispatcher does not serve:
  `resources/list` now answers an empty list (no resources are exposed, so no new data path), and
  a conformance test fails if the advertised capability set and the served method families ever
  differ (#16617). Build-only: business-domain resources are staged into a module-local generated
  root so Quarkus dev mode no longer treats the repository root as a resource root (recursive copy,
  duplicate `HostedOAuthConfiguration` bean); a `check` task fails if a resource root escapes the module.
