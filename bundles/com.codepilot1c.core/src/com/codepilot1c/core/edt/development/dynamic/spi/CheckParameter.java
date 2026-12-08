// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic.spi;

/**
 * Declarative string parameter of a dynamic check.
 *
 * @param name identifier, {@code [A-Za-z][A-Za-z0-9_]{0,39}}
 * @param description human readable purpose, 1..500 characters
 * @param defaultValue initial value used by a project until {@code rule_settings} changes it,
 *        up to 2000 characters, may be empty
 */
public record CheckParameter(String name, String description, String defaultValue) {
    public CheckParameter {
        if (name == null || !name.matches("[A-Za-z][A-Za-z0-9_]{0,39}"))
            throw new IllegalArgumentException("Check parameter name must match [A-Za-z][A-Za-z0-9_]{0,39}: " + name);
        if (description == null || description.isBlank() || description.length() > 500)
            throw new IllegalArgumentException("Check parameter description must contain 1..500 characters: " + name);
        if (defaultValue == null || defaultValue.length() > 2000)
            throw new IllegalArgumentException("Check parameter default value must be at most 2000 characters: " + name);
    }

    public CheckParameter(String name, String description) {
        this(name, description, "");
    }
}
