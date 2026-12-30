#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# GitHub runner-images install-java-tools.sh indexes even ARM JDKs as x64.
# setup-java uses aarch64. Keep the image's cache entries and the action's
# normal multi-JDK exports without asking a remote catalog for a version.
set -euo pipefail

cache="${RUNNER_TOOL_CACHE:?}/Java_Temurin-Hotspot_jdk"

is_native_temurin() {
    local home=$1 release="$1/release"
    [[ -x $home/bin/java && -x $home/bin/javac && -r $release ]] &&
        grep -Fxq 'IMPLEMENTOR="Eclipse Adoptium"' "$release" &&
        grep -Fxq 'OS_ARCH="aarch64"' "$release"
}

for major in 21 25; do
    for entry in "$cache/$major".*/{aarch64,x64}; do
        [[ -f $entry.complete ]] || continue
        dir="${entry%/*}"
        version="${dir##*/}"
        [[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+-[0-9]+(\.[A-Za-z0-9]+)*$ ]] || continue
        is_native_temurin "$entry" || continue
        grep -Fxq "JAVA_VERSION=\"${version%-*}\"" "$entry/release" || continue

        if [[ $entry == */x64 ]]; then
            # A different native entry, even an incomplete one, belongs to the image.
            for target in "$dir/aarch64" "$dir/aarch64.complete"; do
                [[ ! -e $target && ! -L $target ]] || continue 2
            done
            ln -s x64 "$dir/aarch64"
            touch "$dir/aarch64.complete"
        fi
        printf 'Verified aarch64 Temurin %s in the hosted tool cache.\n' "$major"
        continue 2
    done
    # The image publishes package homes independently of its toolcache index.
    # On Ubuntu ARM even these variable names carry the historical X64 suffix.
    var="JAVA_HOME_${major}_X64"
    home=${!var:-}
    if [[ $home == /* && ${home##*/} == "temurin-$major-jdk-arm64" ]] && is_native_temurin "$home"; then
        runtime=$(sed -n 's/^JAVA_RUNTIME_VERSION="\([^"]*\)"$/\1/p' "$home/release")
        if [[ $runtime =~ ^($major\.[0-9]+\.[0-9]+)\+([0-9]+)(-LTS)?$ ]]; then
            version=${BASH_REMATCH[1]}
            build=${BASH_REMATCH[2]}
            dir="$cache/$version-$build"
            if grep -Fxq "JAVA_VERSION=\"$version\"" "$home/release" &&
                mkdir -p "$cache" && mkdir "$dir"; then
                ln -s "$home" "$dir/aarch64"
                touch "$dir/aarch64.complete"
                printf 'Indexed verified aarch64 Temurin %s from the image package.\n' "$major"
                continue
            fi
        fi
    fi
    echo "::error::Hosted ARM image lacks complete aarch64 Temurin JDK $major (see #20455)." >&2
    exit 1
done
