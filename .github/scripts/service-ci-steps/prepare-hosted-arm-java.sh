#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# GitHub runner-images install-java-tools.sh indexes even ARM JDKs as x64.
# setup-java uses aarch64. Keep the image's cache entries and the action's
# normal multi-JDK exports without asking a remote catalog for a version.
set -euo pipefail

cache="${RUNNER_TOOL_CACHE:?}/Java_Temurin-Hotspot_jdk"
for major in 21 25; do
    for entry in "$cache/$major".*/{aarch64,x64}; do
        [[ -f $entry.complete && -x $entry/bin/java && -x $entry/bin/javac ]] || continue
        dir="${entry%/*}"
        version="${dir##*/}"
        [[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+-[0-9]+(\.[A-Za-z0-9]+)*$ ]] || continue
        release="$entry/release"
        [[ -r $release ]] || continue
        grep -Fxq 'IMPLEMENTOR="Eclipse Adoptium"' "$release" || continue
        grep -Fxq 'OS_ARCH="aarch64"' "$release" || continue
        # runner-images drops the fourth component when indexing a CPU update.
        # Compare the full package identity before accepting the shortened key.
        java_version=$(sed -n 's/^JAVA_VERSION="\([^"]*\)"$/\1/p' "$release")
        if [[ $java_version != "${version%-*}" ]]; then
            [[ $java_version =~ ^([0-9]+\.[0-9]+\.[0-9]+)\.[0-9]+$ ]] || continue
            [[ ${BASH_REMATCH[1]} == "${version%-*}" ]] || continue
            grep -Fxq "SEMANTIC_VERSION=\"$java_version+${version#*-}\"" "$release" || continue
        fi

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
    echo "::error::Hosted ARM image lacks complete aarch64 Temurin JDK $major (see #20455)." >&2
    exit 1
done
