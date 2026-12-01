/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
/**
 * Every listener a UI fiber: on the classpath, {@link BlockingListeners} runs each client-to-server
 * invocation in one, so any listener may block on a dialog without starting a UI fiber itself.
 */
@NullMarked
package com.github.mvysny.blockingdialogs.listeners;

import org.jspecify.annotations.NullMarked;
