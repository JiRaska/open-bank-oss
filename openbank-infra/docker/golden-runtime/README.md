# Owned Java 25 golden runtime

Runtime recipe for ADR-0410. `Dockerfile.deploy` in this worktree starts
`FROM openbank-golden-runtime:local`. The image is the measured PoC composition:
Temurin 25 jlink, CDS archives for the default collector and for ZGC, distroless/cc,
`C.UTF-8`, fontconfig, DejaVu, and upstream Expat 2.11.0. uid 100, no shell.

The first local image omitted fonts, locale data and the ZGC archive. That image
failed Java2D text, used ASCII filename encoding, and refused `-Xshare:on` under
ZGC. It is not the runtime this recipe builds.

## Debian package inputs

The font and Expat build stages share `debian-snapshot.sources` and
`debian-snapshot.sha256`. APT verifies Debian's archive signatures and the build
checks each signed InRelease hash against the committed lock. Historical builds
can use the same archived indexes after their signed refresh deadline. Dependency
resolution is repeatable; generated CDS and font caches may still vary.

The golden runtime workflow scans daily. Every normal invocation of
`build-golden-runtime.sh`, including local image publication and CI producers,
checks the signed snapshot deadlines before starting Docker, and expired metadata
stops the build.

`golden-runtime-snapshot.yml` runs daily. When the earliest deadline is three days
away or less, it opens a PR that advances both source URLs and all three InRelease
hashes. It keeps an armed refresh PR unchanged while that PR's own pins are fresh, and
replaces any other leftover on the next run, which retries it.
Merging it rebuilds and deploys every service on this runtime. The Golden runtime
workflow arms auto-merge once its arm64 and amd64 runtime, license and vulnerability
checks pass on that exact commit. When they fail, including on a HIGH or CRITICAL
finding without a fix, the PR stays unarmed and the next daily run tries again. While a
refresh fails, or main has under 48 hours left, the workflow keeps one issue open.

`.trivyignore.yaml` lists the accepted findings, each with a reason and an expiry date.
It applies only to this scan. An expired entry fails the scan again.

To advance the pins by hand:

```
python3 openbank-infra/docker/golden-runtime/advance-debian-snapshot.py --force
```

For explicit local archival reconstruction with expired metadata, export to a
new directory without loading normal deployment tags:

```
bash .github/scripts/build-golden-runtime.sh --historical-rebuild --no-load --oci-dir /tmp/golden-historical
```

This mode accepts only local non-CI invocations and writes `historical-runtime`
and `historical-debug`, separate from normal build contexts. It still checks
snapshot identity and hashes. The ordinary producer paths reject expired metadata.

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
