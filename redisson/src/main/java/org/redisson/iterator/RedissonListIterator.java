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
package org.redisson.iterator;

import java.util.ListIterator;
import java.util.NoSuchElementException;

/**
 *
 * @author Nikita Koksharov
 *
 * @param <V> value type
 */
public abstract class RedissonListIterator<V> implements ListIterator<V> {

    private V prevCurrentValue;
    private V nextCurrentValue;
    private int cursor;
    private int lastReturnedIndex = -1;

    public RedissonListIterator(int startIndex) {
        cursor = startIndex;
    }

    public abstract V getValue(int index);

    public abstract V remove(int index);

    public abstract void fastSet(int index, V value);

    public abstract void add(int index, V value);

    @Override
    public boolean hasNext() {
        nextCurrentValue = getValue(cursor);
        return nextCurrentValue != null;
    }

    @Override
    public V next() {
        if (nextCurrentValue == null && !hasNext()) {
            throw new NoSuchElementException("No such element at index " + cursor);
        }
        V value = nextCurrentValue;
        lastReturnedIndex = cursor++;
        clearPrefetch();
        return value;
    }

    private void clearPrefetch() {
        prevCurrentValue = null;
        nextCurrentValue = null;
    }

    @Override
    public void remove() {
        if (lastReturnedIndex == -1) {
            throw new IllegalStateException();
        }
        remove(lastReturnedIndex);
        if (lastReturnedIndex < cursor) {
            cursor--;
        }
        lastReturnedIndex = -1;
        clearPrefetch();
    }

    @Override
    public boolean hasPrevious() {
        if (cursor <= 0) {
            return false;
        }
        prevCurrentValue = getValue(cursor - 1);
        return prevCurrentValue != null;
    }

    @Override
    public V previous() {
        if (prevCurrentValue == null && !hasPrevious()) {
            throw new NoSuchElementException("No such element at index " + (cursor - 1));
        }
        V value = prevCurrentValue;
        lastReturnedIndex = --cursor;
        clearPrefetch();
        return value;
    }

    @Override
    public int nextIndex() {
        return cursor;
    }

    @Override
    public int previousIndex() {
        return cursor - 1;
    }

    @Override
    public void set(V e) {
        if (lastReturnedIndex == -1) {
            throw new IllegalStateException();
        }

        fastSet(lastReturnedIndex, e);
        clearPrefetch();
    }

    @Override
    public void add(V e) {
        add(cursor, e);
        cursor++;
        lastReturnedIndex = -1;
        clearPrefetch();
    }

}
