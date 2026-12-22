# Owned Java 25 golden runtime

Runtime recipe for ADR-0410. `Dockerfile.deploy` in this worktree starts
`FROM openbank-golden-runtime:local`. The image is the measured PoC composition:
Temurin 25 jlink, CDS archives for the default collector and for ZGC, distroless/cc,
`C.UTF-8`, fontconfig, DejaVu, and upstream Expat 2.11.0. uid 100, no shell.

The first local image omitted fonts, locale data and the ZGC archive. That image
failed Java2D text, used ASCII filename encoding, and refused `-Xshare:on` under
ZGC. It is not the runtime this recipe builds.

Build it before any service image:

```
bash .github/scripts/build-golden-runtime.sh --platform linux/arm64 --oci-dir /tmp/golden-oci
```

The deploy builder uses the docker-container driver, so a service build must pass the OCI layout:

```
docker buildx build \
  --build-context openbank-golden-runtime:local=oci-layout:///tmp/golden-oci/runtime \
  -f .github/workflows/Dockerfile.deploy \
  ...
```

`openbank-golden-runtime:local-debug` is the CI sibling with busybox. Native libraries are resolved by the ELF loader inside the deploy image. The sibling is not a deploy base.

Compose builds `openbank-infra/docker/services/standalone-service.Dockerfile`, whose runtime stage uses the same local tag. Build the golden runtime first, then `docker compose build`.

Representative account and fraud service images have been tested locally on both architectures. Fleet rollout and GitOps convergence require separate verification.
