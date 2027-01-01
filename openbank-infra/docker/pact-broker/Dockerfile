# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

# Rebuild the public Pact Broker release behind #19319. Keep the upstream
# application bundle, entrypoint and Ruby ABI together.
ARG PACT_BROKER_VERSION=3.3.1-pactbroker2.125.0
FROM docker.io/pactfoundation/pact-broker:${PACT_BROKER_VERSION}@sha256:ed3a285d1e54559d5883cec9300f9e7b710cd695827c7de6afbaea040887ce5b

# Neither development tool is in the broker's application bundle. The system
# debugger needs RDoc through IRB, so remove both from the runtime together.
# Only the package-removal layer needs write access to the system Ruby directory.
# nosemgrep: dockerfile-root-user
USER root
RUN set -eu; \
    export GEM_HOME="$(ruby -e 'print Gem.default_dir')"; \
    gem uninstall debug --all --executables --ignore-dependencies; \
    lib="$(ruby -rrbconfig -e 'print RbConfig::CONFIG.fetch("rubylibdir")')"; \
    rm -rf "$lib/rdoc" "$lib/rdoc.rb"; \
    rm -f "$(ruby -e 'print Gem.default_specifications_dir')"/rdoc-*.gemspec \
          /usr/local/bin/rdoc /usr/local/bin/ri

USER ruby
RUN --network=none bundle check
RUN --network=none ruby - <<'RUBY'
abort "expected a nonroot broker" if Process.uid.zero?
%w[debug rdoc].each do |name|
  abort "unexpected gem: #{name}" unless Gem::Specification.find_all_by_name(name).empty?
  begin
    require name
    abort "#{name} is still loadable"
  rescue LoadError => error
    raise unless error.path == name
  end
end
RUBY
