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

import java.util.List;

record SourceOption(String scope, int lastIndex) {
    static final List<String> SCOPES = List.of("none", "body", "signature", "doc", "definition", "symbol", "type", "unit");

    static SourceOption parse(List<String> arguments, int index, String previousScope) {
        String argument = arguments.get(index);
        int equals = argument.indexOf('=');
        if (!matches(equals < 0 ? argument : argument.substring(0, equals))) {
            return null;
        }
        if (previousScope != null) {
            throw new IllegalArgumentException("--context accepts only one scope");
        }
        String scope;
        if (equals >= 0) {
            scope = argument.substring(equals + 1);
        } else if (index + 1 < arguments.size() && SCOPES.contains(arguments.get(index + 1))) {
            scope = arguments.get(++index);
        } else {
            scope = "definition";
        }
        validate(scope);
        return new SourceOption(scope, index);
    }

    static void validate(String scope) {
        if (!SCOPES.contains(scope)) {
            throw new IllegalArgumentException("--context expects one of: " + String.join(", ", SCOPES));
        }
    }

    static boolean completesTarget(List<String> arguments) {
        if (arguments.isEmpty()) {
            return true;
        }
        if (arguments.size() == 2) {
            return matches(arguments.getFirst()) && SCOPES.contains(arguments.getLast());
        }
        if (arguments.size() != 1) {
            return false;
        }
        String argument = arguments.getFirst();
        int equals = argument.indexOf('=');
        return matches(argument) || equals > 0 && matches(argument.substring(0, equals))
                && SCOPES.contains(argument.substring(equals + 1));
    }

    private static boolean matches(String argument) {
        return argument.equals("--context") || argument.equals("-c")
                || argument.equals("--source") || argument.equals("-s");
    }
}
