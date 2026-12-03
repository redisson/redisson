package org.example.codec;

import org.redisson.config.NameMapper;

/**
 * NameMapper living outside the {@code org.redisson} package, used to check that YAML
 * configs can still name custom config services while the tag inspector is active.
 */
public class YamlTestNameMapper implements NameMapper {

    @Override
    public String map(String name) {
        return name;
    }

    @Override
    public String unmap(String name) {
        return name;
    }
}
