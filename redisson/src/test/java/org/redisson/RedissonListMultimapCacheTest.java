package org.redisson;

import org.junit.jupiter.api.Test;
import org.redisson.api.RListMultimapCache;
import org.redisson.api.RMultimapCache;

import java.util.Arrays;
import java.util.List;
import java.util.ListIterator;

import static org.assertj.core.api.Assertions.assertThat;

public class RedissonListMultimapCacheTest extends RedissonBaseMultimapCacheTest {

    @Override
    RMultimapCache<String, String> getMultimapCache(String name) {
        return redisson.getListMultimapCache(name);
    }

    @Test
    public void testValuesIteratorAfterPrevious() {
        RListMultimapCache<String, String> map = redisson.getListMultimapCache("test");
        map.putAll("key", Arrays.asList("a", "b", "c"));
        ListIterator<String> iterator = map.get("key").listIterator(2);
        assertThat(iterator.previous()).isEqualTo("b");
        iterator.set("x");
        assertThat(map.getAll("key")).containsExactly("a", "x", "c");
        iterator.remove();
        assertThat(map.getAll("key")).containsExactly("a", "c");
        assertThat(iterator.nextIndex()).isEqualTo(1);
        assertThat(iterator.next()).isEqualTo("c");
    }

    @Test
    public void testValues() {
        RMultimapCache<String, String> multimap = getMultimapCache("test");
        multimap.put("1", "1");
        multimap.put("1", "2");
        multimap.put("1", "3");
        multimap.put("1", "3");
        
        assertThat(multimap.get("1").size()).isEqualTo(4);
        assertThat(multimap.get("1")).containsExactly("1", "2", "3", "3");
        assertThat(multimap.get("1").remove("3")).isTrue();
        assertThat(multimap.get("1").remove("3")).isTrue();
        assertThat(multimap.get("1").remove("3")).isFalse();
        assertThat(multimap.get("1").contains("3")).isFalse();
        assertThat(multimap.get("1").contains("2")).isTrue();
        assertThat(multimap.get("1").containsAll(Arrays.asList("1"))).isTrue();
        assertThat(multimap.get("1").containsAll(Arrays.asList("1", "2"))).isTrue();
        assertThat(multimap.get("1").retainAll(Arrays.asList("1"))).isTrue();
        assertThat(multimap.get("1").removeAll(Arrays.asList("1"))).isTrue();
    }

    @Test
    public void testRemoveAllDuplicates() {
        RMultimapCache<String, String> multimap = getMultimapCache("test");
        multimap.putAll("1", Arrays.asList("1", "1", "2"));

        assertThat(multimap.get("1").removeAll(Arrays.asList("1"))).isTrue();
        assertThat(multimap.get("1")).containsExactly("2");
        assertThat(multimap.get("1").removeAll(Arrays.asList("1"))).isFalse();
    }

    @Test
    public void testContainsAll() {
        RMultimapCache<String, String> multimap = getMultimapCache("test");
        multimap.put("1", "1");
        multimap.put("1", "2");
        multimap.put("1", "3");
        multimap.put("1", "3");

        assertThat(multimap.get("1").containsAll(List.of("1", "1", "1"))).isTrue();
        assertThat(multimap.get("1").containsAll(List.of("1", "2", "4"))).isFalse();
        assertThat(multimap.get("1").containsAll(List.of("1", "2", "1"))).isTrue();
        assertThat(multimap.get("1").containsAll(List.of("1", "1"))).isTrue();

    }
    
}
