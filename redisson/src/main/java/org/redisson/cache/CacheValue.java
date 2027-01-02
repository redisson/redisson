/**
 * Copyright (c) 2013-2026 Nikita Koksharov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.redisson.cache;

import java.io.Serializable;
import java.util.Objects;


/**
 * 
 * @author Nikita Koksharov
 *
 */
@SuppressWarnings("EqualsHashCode")
public class CacheValue implements Serializable {
    
    private final Object key;
    private final Object value;
    private final boolean fromUpdate;
    
    public CacheValue(Object key, Object value) {
        this(key, value, false);
    }

    public CacheValue(Object key, Object value, boolean fromUpdate) {
        super();
        this.key = key;
        this.value = value;
        this.fromUpdate = fromUpdate;
    }

    public boolean isFromUpdate() {
        return fromUpdate;
    }
    
    public Object getKey() {
        return key;
    }
    
    public Object getValue() {
        return value;
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(value);
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj)
            return true;
        if (obj == null)
            return false;
        if (getClass() != obj.getClass())
            return false;
        CacheValue other = (CacheValue) obj;
        if (value == null) {
            if (other.value != null)
                return false;
        } else if (!value.equals(other.value))
            return false;
        return true;
    }

    @Override
    public String toString() {
        return "CacheValue [key=" + key + ", value=" + value + "]";
    }
    
}
