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
package org.redisson.renewal;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 *
 * @author Nikita Koksharov
 *
 */
public class FastMultilockEntry extends LockEntry {

    private final Map<Long, Collection<String>> registration2fields = new ConcurrentHashMap<>();

    public void addThreadId(long threadId, String lockName, Collection<String> fields, long registrationId) {
        registration2fields.put(registrationId, fields);
        addThreadId(threadId, lockName, registrationId);
    }

    @Override
    public void removeRegistrations(long threadId, Collection<Long> registrationIds) {
        super.removeRegistrations(threadId, registrationIds);
        registration2fields.keySet().removeAll(registrationIds);
    }

    public Map<Collection<String>, List<Long>> getRegistrationIdsByFields(long threadId) {
        Map<Collection<String>, List<Long>> result = new LinkedHashMap<>();
        for (Long registrationId : getRegistrationIds(threadId)) {
            Collection<String> fields = registration2fields.get(registrationId);
            if (fields != null) {
                result.computeIfAbsent(fields, k -> new ArrayList<>()).add(registrationId);
            }
        }
        return result;
    }

}
