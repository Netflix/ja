/*
 * Copyright 2026 Netflix, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */

package com.netflix.tools.ja;

import java.io.IOException;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleDescriptor.Provides;
import java.lang.module.ModuleDescriptor.Requires;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Source modules that provide services used by a module graph without being required by it.
 *
 * <p>{@code java -m} binds service providers from every observable module, but jig resolves only
 * the {@code requires} closure of its roots. ja adds these providers to the resolution so a module
 * that only {@code provides} an implementation still reaches the module path.
 */
final class ServiceProviders {
    private ServiceProviders() {}

    static List<String> unrequired(ModuleSourcePath sources, Collection<String> roots) throws IOException {
        var descriptors = new LinkedHashMap<String, ModuleDescriptor>();
        for (var module : sources.modules().entrySet()) {
            descriptors.put(module.getKey(), ModuleInfo.descriptor(ModuleInfo.descriptorPath(module.getValue())));
        }
        var graph = closure(descriptors, roots);
        var providers = new ArrayList<String>();
        boolean changed = true;
        while (changed) {
            changed = false;
            var used = new LinkedHashSet<String>();
            graph.stream().map(descriptors::get).forEach(descriptor -> used.addAll(descriptor.uses()));
            for (var descriptor : descriptors.values()) {
                if (!graph.contains(descriptor.name()) && descriptor.provides().stream()
                        .map(Provides::service)
                        .anyMatch(used::contains)) {
                    providers.add(descriptor.name());
                    graph.addAll(closure(descriptors, List.of(descriptor.name())));
                    changed = true;
                }
            }
        }
        return List.copyOf(providers);
    }

    /** Source modules reachable from the roots through {@code requires}. */
    private static Set<String> closure(Map<String, ModuleDescriptor> descriptors, Collection<String> roots) {
        var reachable = new LinkedHashSet<String>();
        var pending = new ArrayDeque<>(roots);
        while (!pending.isEmpty()) {
            var descriptor = descriptors.get(pending.removeFirst());
            if (descriptor != null && reachable.add(descriptor.name())) {
                descriptor.requires().stream().map(Requires::name).forEach(pending::add);
            }
        }
        return reachable;
    }
}
