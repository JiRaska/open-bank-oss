# syntax=docker/dockerfile:1
#
# Owned Java 25 golden runtime for every Quarkus service image (ADR-0410).
# OS layer: distroless/cc (glibc + libstdc++), which ONNX and RocksDB need.
# JVM: Eclipse Temurin 25 jlink of the Temurin JRE module set, with CDS archives
# for the default collector and for ZGC, which the fleet entrypoint selects.
# Java2D text needs fontconfig and DejaVu. Distroless/cc ships neither.
# Debian libexpat1 2.9.0 still carries unfixed HIGH findings, so this image
# builds upstream Expat 2.11.0. libuuid is not copied: fontconfig does not link it.
# No apt, no shell, no package manager. uid 100 / gid 101 match the fleet pin.
#
# Dockerfile.deploy FROMs openbank-golden-runtime:local. The deploy builder uses the
# docker-container driver, which cannot see a daemon-local tag, so every producer
# builds this file and passes the result as a named build context. Native
# libraries are resolved with the ELF loader inside this deploy image. The debug
# sibling is the only image allowed to carry busybox. It is not a deploy base.

FROM eclipse-temurin:25-jdk@sha256:a3004be8af9de358fb952d3535a3c3475d16d32430b9dff29f91a6fb8f9c8677 AS jdk

FROM eclipse-temurin:25-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a AS temurin-jre

FROM jdk AS jlink
COPY --from=temurin-jre /opt/java/openjdk /tmp/temurin-jre
COPY HealthProbe.java /tmp/HealthProbe.java
RUN mods="$(/tmp/temurin-jre/bin/java --list-modules | sed 's/@.*//' | paste -sd, -)" \
 && echo "jlink modules: $mods" \
 && jlink --module-path /opt/java/openjdk/jmods \
      --add-modules "$mods" \
      --strip-debug \
      --no-man-pages \
      --no-header-files \
      --compress=zip-6 \
      --output /opt/jlinked \
 && /opt/jlinked/bin/java -Xshare:dump \
 && /opt/jlinked/bin/java -XX:+UseZGC -Xshare:dump \
 && /opt/jlinked/bin/java -Xshare:on -version \
 && /opt/jlinked/bin/java -XX:+UseZGC -Xshare:on -version \
 && mkdir -p /opt/health \
 && /opt/java/openjdk/bin/javac --release 25 -d /opt/health /tmp/HealthProbe.java

# Both APT stages consume the same three archived, signature-verified package
# indexes. The signed release hashes pin the exact archive contents; disable
# Valid-Until only for these immutable sources so historical builds still work.
FROM debian:trixie-slim@sha256:353279db7fe205451ab3aaf24621c31ce51c344b72fc8a1e9e8003dc03833747 AS debian-build-base
# Debian slim need not include CA certificates. Use the CA bundle already in
# the pinned Temurin input for HTTPS before installing any packages.
COPY --from=temurin-jre /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/ca-certificates.crt
RUN rm -f /etc/apt/sources.list /etc/apt/sources.list.d/*
COPY debian-snapshot.sources /etc/apt/sources.list.d/debian.sources
COPY debian-snapshot.sha256 /tmp/debian-snapshot.sha256
RUN printf '%s\n' 'Acquire::https::CaInfo "/etc/ssl/certs/ca-certificates.crt";' \
      > /etc/apt/apt.conf.d/99openbank-snapshot-ca

FROM debian-build-base AS fonts
RUN set -eu; \
    arch="$(dpkg --print-architecture)"; \
    case "$arch" in \
      arm64) multiarch=aarch64-linux-gnu ;; \
      amd64) multiarch=x86_64-linux-gnu ;; \
      *) echo "unsupported architecture $arch" >&2; exit 1 ;; \
    esac; \
    apt-get -o APT::Update::Error-Mode=any update; \
    (cd /var/lib/apt/lists && sha256sum --check /tmp/debian-snapshot.sha256); \
    apt-get install -y --no-install-recommends fontconfig fonts-dejavu-core; \
    rm -rf /var/lib/apt/lists/*; \
    rm /tmp/debian-snapshot.sha256; \
    fc-cache -f; \
    mkdir -p "/out/root/usr/lib/$multiarch" /out/root/usr/share/fonts /out/root/etc \
             /out/root/usr/lib/locale /out/root/var/cache /out/status; \
    cp -a /usr/share/fonts/truetype /out/root/usr/share/fonts/; \
    cp -a /etc/fonts /out/root/etc/fonts; \
    cp -a /var/cache/fontconfig /out/root/var/cache/; \
    cp -a /usr/lib/locale/C.utf8 /out/root/usr/lib/locale/; \
    for lib in libfontconfig.so.1 libfreetype.so.6 libpng16.so.16 \
               libbrotlidec.so.1 libbrotlicommon.so.1 libbz2.so.1.0; do \
      if [ -e "/usr/lib/$multiarch/$lib" ]; then \
        cp -a /usr/lib/"$multiarch"/$lib* "/out/root/usr/lib/$multiarch/"; \
      else \
        cp -a /lib/"$multiarch"/$lib* "/out/root/usr/lib/$multiarch/"; \
      fi; \
    done; \
    for pkg in fontconfig-config fonts-dejavu-core fonts-dejavu-mono \
               libfontconfig1 libfreetype6 libpng16-16t64 libbrotli1 libbz2-1.0; do \
      dpkg-query -s "$pkg" > "/out/status/$pkg"; \
      mkdir -p "/out/root/usr/share/doc/$pkg"; \
      test -s "/usr/share/doc/$pkg/copyright"; \
      cp -L "/usr/share/doc/$pkg/copyright" "/out/root/usr/share/doc/$pkg/copyright"; \
    done; \
    mkdir -p /out/root/usr/share/doc/libc-bin; \
    test -s /usr/share/doc/libc-bin/copyright; \
    cp -L /usr/share/doc/libc-bin/copyright /out/root/usr/share/doc/libc-bin/copyright; \
    cp -a /usr/share/common-licenses /out/root/usr/share/

# Upstream 2.11.0 is the current tagged release. The tarball hash is the
# published sha256 of expat-2.11.0.tar.gz.
FROM debian-build-base AS expat
RUN set -eu; \
    arch="$(dpkg --print-architecture)"; \
    case "$arch" in \
      arm64) multiarch=aarch64-linux-gnu ;; \
      amd64) multiarch=x86_64-linux-gnu ;; \
      *) echo "unsupported architecture $arch" >&2; exit 1 ;; \
    esac; \
    apt-get -o APT::Update::Error-Mode=any update; \
    (cd /var/lib/apt/lists && sha256sum --check /tmp/debian-snapshot.sha256); \
    apt-get install -y --no-install-recommends ca-certificates curl gcc g++ libc6-dev make; \
    rm -rf /var/lib/apt/lists/*; \
    rm /tmp/debian-snapshot.sha256; \
    curl -fsSL -o /tmp/expat.tar.gz https://github.com/libexpat/libexpat/releases/download/R_2_11_0/expat-2.11.0.tar.gz; \
    echo "b3e3fcbb629e4d357a9cc0af5b146b85959bcf1cefe87e529d2c0a9234be737f  /tmp/expat.tar.gz" | sha256sum -c; \
    tar -C /tmp -xf /tmp/expat.tar.gz; \
    cd /tmp/expat-2.11.0; \
    ./configure --prefix=/opt/expat --disable-static --without-docbook --without-examples --without-tests; \
    make -j"$(nproc)"; \
    make install; \
    mkdir -p "/out/root/usr/lib/$multiarch" /out/status; \
    cp -a /opt/expat/lib/libexpat.so.1.14.0 "/out/root/usr/lib/$multiarch/"; \
    ln -s libexpat.so.1.14.0 "/out/root/usr/lib/$multiarch/libexpat.so.1"; \
    mkdir -p /out/root/usr/share/doc/libexpat1; \
    test -s COPYING; \
    cp COPYING /out/root/usr/share/doc/libexpat1/copyright; \
    printf '%s\n' \
      'Package: libexpat1' \
      'Status: install ok installed' \
      'Priority: optional' \
      'Section: libs' \
      "Architecture: $arch" \
      'Version: 2.11.0' \
      'Description: upstream Expat 2.11.0 built for the OpenBank golden runtime' \
      > /out/status/libexpat1

# Debug sibling keeps busybox. Native-library checks run the ELF loader inside
# the deploy image itself, which has no shell and no ldd. This stage is not a
# deploy base, and it is not the default build target: runtime stays last.
FROM gcr.io/distroless/cc-debian13:debug@sha256:83d77aa79d94f59196cd465202a399b02b8ddd3b8353153b11c07915accac78e AS debug
COPY passwd /etc/passwd
COPY group /etc/group
COPY --from=jlink /opt/jlinked /opt/java/openjdk
COPY --from=jlink /opt/health /opt/openbank/health
COPY --from=fonts /out/root/ /
COPY --from=expat /out/root/ /
COPY --from=fonts /out/status/ /var/lib/dpkg/status.d/
COPY --from=expat /out/status/libexpat1 /var/lib/dpkg/status.d/libexpat1
ENV JAVA_HOME=/opt/java/openjdk \
    PATH=/opt/java/openjdk/bin:/busybox:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    LANG=C.UTF-8 \
    LC_ALL=C.UTF-8 \
    SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt
USER 0
WORKDIR /app

FROM gcr.io/distroless/cc-debian13:nonroot@sha256:147226966a55b5d45e282d5c504872f2b0abcc2ef2a3a7eba44f8e175f872bdd AS runtime
COPY passwd /etc/passwd
COPY group /etc/group
COPY --from=jlink /opt/jlinked /opt/java/openjdk
COPY --from=jlink /opt/health /opt/openbank/health
COPY --from=fonts /out/root/ /
COPY --from=expat /out/root/ /
COPY --from=fonts /out/status/ /var/lib/dpkg/status.d/
COPY --from=expat /out/status/libexpat1 /var/lib/dpkg/status.d/libexpat1
ENV JAVA_HOME=/opt/java/openjdk \
    PATH=/opt/java/openjdk/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    LANG=C.UTF-8 \
    LC_ALL=C.UTF-8 \
    SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt
USER 100:101
WORKDIR /app
