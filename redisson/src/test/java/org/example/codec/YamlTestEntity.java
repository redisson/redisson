package org.example.codec;

import org.redisson.api.annotation.REntity;

/**
 * Entity living outside the {@code org.redisson} package, used to check that expired-entity
 * events still resolve registered entity classes while the class name comes from Redis data.
 */
@REntity
public class YamlTestEntity {
}
