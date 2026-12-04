# Copyright 2026 Martin Vysny
#
# Licensed under the Apache License, Version 2.0. See the LICENSE file in the
# project root for the full license text.

# v-herd.app starts this after `./gradlew stage`; it is no shell, hence `env`
web: env SERVER_PORT=$PORT JAVA_OPTS=-Xmx200m testapp-loom/build/install/testapp-loom/bin/testapp-loom
