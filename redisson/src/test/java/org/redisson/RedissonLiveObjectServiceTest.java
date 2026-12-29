package org.redisson;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.redisson.api.*;
import org.redisson.api.annotation.*;
import org.redisson.api.condition.Conditions;
import org.redisson.codec.JsonJacksonCodec;
import org.redisson.liveobject.resolver.DefaultNamingScheme;
import org.redisson.liveobject.resolver.LongGenerator;
import org.redisson.liveobject.resolver.UUIDGenerator;

import java.io.Serializable;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.*;

/**
 *
 * @author Rui Gu (https://github.com/jackygurui)
 * @author Nikita Koksharov
 */
public class RedissonLiveObjectServiceTest extends RedisDockerTest {

    @REntity
    public static class TestEnum implements Serializable {
        
        public enum MyEnum {A, B}
        
        @RId
        private String id;
        private MyEnum myEnum1;
        private MyEnum myEnum2;
        
        public String getId() {
            return id;
        }
        public void setId(String id) {
            this.id = id;
        }
        
        public MyEnum getMyEnum1() {
            return myEnum1;
        }
        public void setMyEnum1(MyEnum myEnum1) {
            this.myEnum1 = myEnum1;
        }
        
        public MyEnum getMyEnum2() {
            return myEnum2;
        }
        public void setMyEnum2(MyEnum myEnum2) {
            this.myEnum2 = myEnum2;
        }

    }

    public static class MyClass {

        private String value;

        public MyClass(String value) {
            this.value = value;
        }

        public String getValue() {
            return value;
        }

        public void setValue(String value) {
            this.value = value;
        }
    }

    @REntity
    public static class TestREntity implements Comparable<TestREntity>, Serializable {

        @RId
        private String name;
        private String value;
        private transient MyClass myClass;

        protected TestREntity() {
        }
        
        public TestREntity(String name) {
            this.name = name;
        }

        public TestREntity(String name, String value) {
            super();
            this.name = name;
            this.value = value;
        }

        public MyClass getMyClass() {
            return myClass;
        }

        public void setMyClass(MyClass myClass) {
            this.myClass = myClass;
        }

        public String getName() {
            return name;
        }

        public String getValue() {
            return value;
        }

        public void setName(String name) {
            this.name = name;
        }

        public void setValue(String value) {
            this.value = value;
        }

        @Override
        public int compareTo(TestREntity o) {
            int res = name.compareTo(o.name);
            if (res == 0) {
                return value.compareTo(o.value);
            }
            return res;
        }
    }

    @REntity
    public static class TestREntityWithRMap implements Comparable<TestREntityWithRMap>, Serializable {

        @RId
        private String name;
        private RMap value;

        protected TestREntityWithRMap() {
        }
        
        public TestREntityWithRMap(String name) {
            this.name = name;
        }

        public TestREntityWithRMap(String name, RMap value) {
            super();
            this.name = name;
            this.value = value;
        }

        public String getName() {
            return name;
        }

        public RMap getValue() {
            return value;
        }

        public void setName(String name) {
            this.name = name;
        }

        public void setValue(RMap value) {
            this.value = value;
        }

        @Override
        public int compareTo(TestREntityWithRMap o) {
            int res = name.compareTo(o.name);
            if (res == 0 || value != null || o.value != null) {
                if (value.getName() == null) {
                    return -1;
                }
                return value.getName().compareTo(o.value.getName());
            }
            return res;
        }
    }

    @REntity
    public static class TestREntityWithMap implements Comparable<TestREntityWithMap>, Serializable {

        @RId(generator = UUIDGenerator.class)
        private String name;
        private Map value;
        
        public TestREntityWithMap() {
        }

        public TestREntityWithMap(String name) {
            this.name = name;
        }

        public TestREntityWithMap(String name, Map value) {
            super();
            this.name = name;
            this.value = value;
        }

        public String getName() {
            return name;
        }

        public Map getValue() {
            return value;
        }

        public void setName(String name) {
            this.name = name;
        }

        public void setValue(Map value) {
            this.value = value;
        }

        @Override
        public int compareTo(TestREntityWithMap o) {
            return name.compareTo(o.name);
        }
    }

    @REntity
    public static class TestREntityIdNested implements Comparable<TestREntityIdNested>, Serializable {

        @RId
        private TestREntity name;
        private String value;

        public TestREntityIdNested(TestREntity name) {
            this.name = name;
        }

        public TestREntityIdNested(TestREntity name, String value) {
            super();
            this.name = name;
            this.value = value;
        }

        public TestREntity getName() {
            return name;
        }

        public String getValue() {
            return value;
        }

        public void setName(TestREntity name) {
            this.name = name;
        }

        public void setValue(String value) {
            this.value = value;
        }

        @Override
        public int compareTo(TestREntityIdNested o) {
            int res = name.compareTo(o.name);
            if (res == 0 || value != null || o.value != null) {
                return value.compareTo(o.value);
            }
            return res;
        }
    }

    @REntity
    public static class TestREntityValueNested implements Comparable<TestREntityValueNested>, Serializable {

        @RId
        private String name;
        private TestREntityWithRMap value;

        protected TestREntityValueNested() {
        }
        
        public TestREntityValueNested(String name) {
            this.name = name;
        }

        public TestREntityValueNested(String name, TestREntityWithRMap value) {
            super();
            this.name = name;
            this.value = value;
        }

        public String getName() {
            return name;
        }

        public TestREntityWithRMap getValue() {
            return value;
        }

        public void setName(String name) {
            this.name = name;
        }

        public void setValue(TestREntityWithRMap value) {
            this.value = value;
        }

        @Override
        public int compareTo(TestREntityValueNested o) {
            int res = name.compareTo(o.name);
            if (res == 0 || value != null || o.value != null) {
                return value.compareTo(o.value);
            }
            return res;
        }
    }

    @REntity
    public static class TestIndexed implements Serializable {
        
        @RId
        private String id;
        @RIndex
        private String name1;
        @RIndex
        private String name2;
        @RIndex
        private Integer num1;
        @RIndex
        private Boolean bool1;
        @RIndex
        private TestIndexed obj;
        @RIndex
        private int num2;
        @RIndex
        private List<String> tags;
        @RIndex
        private Set<Integer> scores;
        @RIndex
        private String[] aliases;

        private List<Long> coll;

        protected TestIndexed() {
        }
        
        public TestIndexed(String id) {
            super();
            this.id = id;
        }

        public String getId() {
            return id;
        }

        public List<Long> getColl() {
            return coll;
        }

        public void setColl(List<Long> coll) {
            this.coll = coll;
        }

        public Boolean getBool1() {
            return bool1;
        }
        public void setBool1(Boolean bool1) {
            this.bool1 = bool1;
        }

        public String getName1() {
            return name1;
        }
        public void setName1(String name1) {
            this.name1 = name1;
        }

        public Integer getNum1() {
            return num1;
        }
        public void setNum1(Integer num1) {
            this.num1 = num1;
        }

        public TestIndexed getObj() {
            return obj;
        }
        public void setObj(TestIndexed obj) {
            this.obj = obj;
        }

        public String getName2() {
            return name2;
        }

        public void setName2(String name2) {
            this.name2 = name2;
        }

        public int getNum2() {
            return num2;
        }

        public void setNum2(int num2) {
            this.num2 = num2;
        }

        public List<String> getTags() {
            return tags;
        }

        public void setTags(List<String> tags) {
            this.tags = tags;
        }

        public Set<Integer> getScores() {
            return scores;
        }

        public void setScores(Set<Integer> scores) {
            this.scores = scores;
        }

        public String[] getAliases() {
            return aliases;
        }

        public void setAliases(String[] aliases) {
            this.aliases = aliases;
        }
    }

    @Test
    public void testIndexedPersist() {
        RLiveObjectService liveObjectService = redisson.getLiveObjectService();
        TestIndexed item1 = new TestIndexed("1");
        item1.setName1("testnma");
        item1.setName2("gfgfgf");
        item1.setNum1(123);

        TestIndexed item2 = new TestIndexed("2");

        List<TestIndexed> s = liveObjectService.persist(item1, item2);
        assertThat(s.get(0).getId()).isEqualTo(item1.getId());
        assertThat(s.get(1).getId()).isEqualTo(item2.getId());
    }

    @Test
    public void testIndexRemoval() {
        RLiveObjectService liveObjectService = redisson.getLiveObjectService();
        TestIndexed item1 = new TestIndexed("1");
        item1.setName1("testnma");
        item1.setName2("gfgfgf");
        item1.setNum1(123);
        liveObjectService.persist(item1);
        assertThat(redisson.getKeys().count()).isEqualTo(7);

        liveObjectService.delete(TestIndexed.class, "1");
        assertThat(redisson.getKeys().count()).isEqualTo(0);
    }

    @Test
    public void testFindIn() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestIndexed t1 = new TestIndexed("1");
        t1.setNum1(1);
        t1.setName1("common");
        t1.setName2("value1");
        t1 = s.persist(t1);

        TestIndexed t2 = new TestIndexed("2");
        t2.setNum1(1);
        t2.setName1("common");
        t2.setName2("value2");
        t2 = s.persist(t2);

        TestIndexed t3 = new TestIndexed("3");
        t3.setNum1(1);
        t3.setName1("common");
        t3.setName2("value3");
        t3 = s.persist(t3);

        RScoredSortedSet<Object> t = redisson.getScoredSortedSet("redisson_live_object_index:{org.redisson.RedissonLiveObjectServiceTest$TestIndexed}:num2");
        assertThat(t).hasSize(3);

        Collection<TestIndexed> objects2 = s.find(TestIndexed.class, Conditions.and(
                Conditions.in("num1", 1, 2),
                Conditions.in("name2", "value1", "value2")));
        assertThat(objects2).hasSize(2);
        for (TestIndexed testIndexed : objects2) {
            assertThat(testIndexed.getId()).isIn("1", "2");
        }
    }

    @Test
    public void testCollectionIndexPersistAndFind() {
        RLiveObjectService s = redisson.getLiveObjectService();

        TestIndexed t1 = new TestIndexed("1");
        t1.setTags(Arrays.asList("java", "redis"));
        t1.setScores(new HashSet<>(Arrays.asList(10, 20)));
        t1.setAliases(new String[]{"foo", "bar"});
        t1 = s.persist(t1);

        TestIndexed t2 = new TestIndexed("2");
        t2.setTags(Arrays.asList("java", "mongodb"));
        t2.setScores(new HashSet<>(Arrays.asList(20, 30)));
        t2.setAliases(new String[]{"bar", "baz"});
        t2 = s.persist(t2);

        Collection<TestIndexed> result = s.find(TestIndexed.class, Conditions.eq("tags", "java"));
        assertThat(result).hasSize(2);

        result = s.find(TestIndexed.class, Conditions.eq("scores", 20));
        assertThat(result).hasSize(2);

        result = s.find(TestIndexed.class, Conditions.eq("aliases", "bar"));
        assertThat(result).hasSize(2);

        result = s.find(TestIndexed.class, Conditions.eq("tags", "redis"));
        assertThat(result).hasSize(1);
        assertThat(result.iterator().next().getId()).isEqualTo("1");

        result = s.find(TestIndexed.class, Conditions.in("tags", "redis", "mongodb"));
        assertThat(result).hasSize(2);
    }

    @Test
    public void testCollectionIndexUpdate() {
        RLiveObjectService s = redisson.getLiveObjectService();

        TestIndexed t1 = new TestIndexed("1");
        t1.setTags(Arrays.asList("java", "redis"));
        t1 = s.persist(t1);

        t1.setTags(Arrays.asList("python", "redis"));

        Collection<TestIndexed> result = s.find(TestIndexed.class, Conditions.eq("tags", "java"));
        assertThat(result).isEmpty();

        result = s.find(TestIndexed.class, Conditions.eq("tags", "python"));
        assertThat(result).hasSize(1);
        assertThat(result.iterator().next().getId()).isEqualTo("1");

        result = s.find(TestIndexed.class, Conditions.eq("tags", "redis"));
        assertThat(result).hasSize(1);
    }

    @Test
    public void testCollectionIndexDelete() {
        RLiveObjectService s = redisson.getLiveObjectService();

        TestIndexed t1 = new TestIndexed("1");
        t1.setTags(Arrays.asList("java", "redis"));
        t1 = s.persist(t1);

        TestIndexed t2 = new TestIndexed("2");
        t2.setTags(Arrays.asList("java", "mongodb"));
        t2 = s.persist(t2);

        s.delete(TestIndexed.class, "1");

        Collection<TestIndexed> result = s.find(TestIndexed.class, Conditions.eq("tags", "java"));
        assertThat(result).hasSize(1);
        assertThat(result.iterator().next().getId()).isEqualTo("2");

        result = s.find(TestIndexed.class, Conditions.eq("tags", "redis"));
        assertThat(result).isEmpty();
    }

    @Test
    public void testCollectionIndexGt() {
        RLiveObjectService s = redisson.getLiveObjectService();

        TestIndexed t1 = new TestIndexed("1");
        t1.setScores(new HashSet<>(Arrays.asList(10, 20, 30)));
        s.persist(t1);

        Collection<TestIndexed> result = s.find(TestIndexed.class, Conditions.gt("scores", 15));
        assertThat(result).hasSize(1);
        assertThat(result.iterator().next().getId()).isEqualTo("1");
    }

    @Test
    public void testCollectionIndexDirectMutation() {
        RLiveObjectService s = redisson.getLiveObjectService();

        TestIndexed t1 = new TestIndexed("1");
        t1.setTags(new ArrayList<>(Arrays.asList("java", "redis")));
        t1 = s.persist(t1);

        // Mutate collection directly via getter — should update index
        t1.getTags().add("kotlin");
        assertThat(t1.getTags()).contains("kotlin");

        Collection<TestIndexed> result = s.find(TestIndexed.class, Conditions.eq("tags", "kotlin"));
        assertThat(result).hasSize(1);
        assertThat(result.iterator().next().getId()).isEqualTo("1");
    }

    @Test
    public void testCollectionIndexRemoveElement() {
        RLiveObjectService s = redisson.getLiveObjectService();

        TestIndexed t1 = new TestIndexed("1");
        t1.setTags(new ArrayList<>(Arrays.asList("java", "redis", "go")));
        t1 = s.persist(t1);

        t1.getTags().remove("java");

        Collection<TestIndexed> result = s.find(TestIndexed.class, Conditions.eq("tags", "java"));
        assertThat(result).isEmpty();

        result = s.find(TestIndexed.class, Conditions.eq("tags", "redis"));
        assertThat(result).hasSize(1);

        result = s.find(TestIndexed.class, Conditions.eq("tags", "go"));
        assertThat(result).hasSize(1);
    }

    @Test
    public void testCollectionIndexClearCollection() {
        RLiveObjectService s = redisson.getLiveObjectService();

        TestIndexed t1 = new TestIndexed("1");
        t1.setTags(new ArrayList<>(Arrays.asList("java", "redis")));
        t1 = s.persist(t1);

        t1.getTags().clear();

        Collection<TestIndexed> result = s.find(TestIndexed.class, Conditions.eq("tags", "java"));
        assertThat(result).isEmpty();

        result = s.find(TestIndexed.class, Conditions.eq("tags", "redis"));
        assertThat(result).isEmpty();
    }

    @Test
    public void testCollectionIndexAddAll() {
        RLiveObjectService s = redisson.getLiveObjectService();

        TestIndexed t1 = new TestIndexed("1");
        t1.setTags(new ArrayList<>(Arrays.asList("java")));
        t1 = s.persist(t1);

        t1.getTags().addAll(Arrays.asList("go", "rust"));

        Collection<TestIndexed> result = s.find(TestIndexed.class, Conditions.eq("tags", "go"));
        assertThat(result).hasSize(1);
        assertThat(result.iterator().next().getId()).isEqualTo("1");

        result = s.find(TestIndexed.class, Conditions.eq("tags", "rust"));
        assertThat(result).hasSize(1);

        result = s.find(TestIndexed.class, Conditions.eq("tags", "java"));
        assertThat(result).hasSize(1);
    }

    @Test
    public void testCollectionIndexRangeEmpty() {
        RLiveObjectService s = redisson.getLiveObjectService();

        TestIndexed t1 = new TestIndexed("1");
        t1.setScores(new HashSet<>(Arrays.asList(10, 20)));
        s.persist(t1);

        Collection<TestIndexed> result = s.find(TestIndexed.class, Conditions.gt("scores", 100));
        assertThat(result).isEmpty();
    }

    @Test
    public void testCollectionIndexRangeBoundary() {
        RLiveObjectService s = redisson.getLiveObjectService();

        TestIndexed t1 = new TestIndexed("1");
        t1.setScores(new HashSet<>(Arrays.asList(10)));
        s.persist(t1);

        Collection<TestIndexed> result = s.find(TestIndexed.class, Conditions.gt("scores", 10));
        assertThat(result).isEmpty();

        result = s.find(TestIndexed.class, Conditions.ge("scores", 10));
        assertThat(result).hasSize(1);
        assertThat(result.iterator().next().getId()).isEqualTo("1");
    }

    @Test
    public void testCollectionIndexRangeOr() {
        RLiveObjectService s = redisson.getLiveObjectService();

        TestIndexed t1 = new TestIndexed("1");
        t1.setScores(new HashSet<>(Arrays.asList(50)));
        s.persist(t1);

        TestIndexed t2 = new TestIndexed("2");
        t2.setScores(new HashSet<>(Arrays.asList(3)));
        s.persist(t2);

        Collection<TestIndexed> result = s.find(TestIndexed.class,
                Conditions.or(Conditions.gt("scores", 40), Conditions.lt("scores", 5)));
        assertThat(result).hasSize(2);
    }

    @Test
    public void testCollectionIndexRangeAnd() {
        RLiveObjectService s = redisson.getLiveObjectService();

        TestIndexed t1 = new TestIndexed("1");
        t1.setTags(new ArrayList<>(Arrays.asList("a", "b")));
        t1.setScores(new HashSet<>(Arrays.asList(80)));
        s.persist(t1);

        TestIndexed t2 = new TestIndexed("2");
        t2.setTags(new ArrayList<>(Arrays.asList("a")));
        t2.setScores(new HashSet<>(Arrays.asList(5)));
        s.persist(t2);

        Collection<TestIndexed> result = s.find(TestIndexed.class,
                Conditions.and(Conditions.eq("tags", "a"), Conditions.gt("scores", 10)));
        assertThat(result).hasSize(1);
        assertThat(result.iterator().next().getId()).isEqualTo("1");
    }

    @Test
    public void testCollectionIndexLtLe() {
        RLiveObjectService s = redisson.getLiveObjectService();

        TestIndexed t1 = new TestIndexed("1");
        t1.setScores(new HashSet<>(Arrays.asList(5, 10)));
        s.persist(t1);

        TestIndexed t2 = new TestIndexed("2");
        t2.setScores(new HashSet<>(Arrays.asList(50)));
        s.persist(t2);

        Collection<TestIndexed> result = s.find(TestIndexed.class, Conditions.lt("scores", 10));
        assertThat(result).hasSize(1);
        assertThat(result.iterator().next().getId()).isEqualTo("1");

        result = s.find(TestIndexed.class, Conditions.le("scores", 15));
        assertThat(result).hasSize(1);
        assertThat(result.iterator().next().getId()).isEqualTo("1");
    }

    @Test
    public void testFindEq2() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestIndexed t1 = new TestIndexed("1");
        t1.setNum1(1);
        t1.setName1("common");
        t1.setName2(";asdlkfj");
        t1 = s.persist(t1);

        TestIndexed t2 = new TestIndexed("2");
        t2.setNum1(1);
        t2.setName1("common");
        t2.setName2("893123");
        t2 = s.persist(t2);

        TestIndexed t3 = new TestIndexed("3");
        t3.setNum1(1);
        t3.setName1("common");
        t3.setName2("hkf;glhsdfg");
        t3 = s.persist(t3);

        Collection<TestIndexed> objects2 = s.find(TestIndexed.class, Conditions.and(
                Conditions.eq("num1", 1),
                Conditions.eq("name1", "jkflasdf"),
                Conditions.eq("name2", "fdfdf")));
        assertThat(objects2).isEmpty();

        Collection<TestIndexed> objects1 = s.find(TestIndexed.class, Conditions.and(
        Conditions.eq("num1", 1),
        Conditions.eq("name1", "common"),
        Conditions.eq("name2", "hkf;glhsdfg")));
        assertThat(objects1).hasSize(1);
    }

    @Test
    public void testFindLe() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestIndexed t1 = new TestIndexed("1");
        t1.setNum1(12);
        t1 = s.persist(t1);
        
        TestIndexed t2 = new TestIndexed("2");
        t2.setNum1(10);
        t2 = s.persist(t2);

        Collection<TestIndexed> objects2 = s.find(TestIndexed.class, Conditions.le("num1", 9));
        assertThat(objects2).isEmpty();
        
        Collection<TestIndexed> objects0 = s.find(TestIndexed.class, Conditions.le("num1", 12));
        assertThat(objects0).hasSize(2);
        Iterator<TestIndexed> iter = objects0.iterator();
        TestIndexed obj1 = iter.next();
        assertThat(obj1.getId()).isEqualTo(t1.getId());
        TestIndexed obj2 = iter.next();
        assertThat(obj2.getId()).isEqualTo(t2.getId());

        s.delete(t1);
        s.delete(t2);
        
        Collection<TestIndexed> objects3 = s.find(TestIndexed.class, Conditions.le("num1", 12));
        assertThat(objects3).isEmpty();

        TestIndexed t3 = new TestIndexed("3");
        t3.setName1("test31");
        t3.setNum1(32);
        t3.setBool1(false);
        t3 = s.persist(t3);
        
        TestIndexed t4 = new TestIndexed("4");
        t4 = s.persist(t4);
        t4.setName1("test41");
        t4.setNum1(42);
        t4.setBool1(true);

        Collection<TestIndexed> objects4 = s.find(TestIndexed.class, Conditions.or(Conditions.le("num1", 30), Conditions.le("num1", 32)));
        assertThat(objects4).hasSize(1);

        Collection<TestIndexed> objects41 = s.find(TestIndexed.class, Conditions.or(Conditions.le("num1", 31), Conditions.lt("num1", -1)));
        assertThat(objects41).hasSize(0);

        Collection<TestIndexed> objects5 = s.find(TestIndexed.class, Conditions.or(Conditions.and(Conditions.eq("name1", "test31"), Conditions.le("num1", 32)), 
                                                                    Conditions.and(Conditions.eq("name1", "test41"), Conditions.le("num1", 42))));
        assertThat(objects5).hasSize(2);
        
        Collection<TestIndexed> objects6 = s.find(TestIndexed.class, Conditions.or(Conditions.eq("name1", "test34"), 
                                                                     Conditions.and(Conditions.eq("name1", "test41"), Conditions.le("num1", 42))));
        assertThat(objects6.iterator().next().getId()).isEqualTo("4");
    }
    
    @Test
    public void testFindLt() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestIndexed t1 = new TestIndexed("1");
        t1.setNum1(12);
        t1 = s.persist(t1);
        
        TestIndexed t2 = new TestIndexed("2");
        t2.setNum1(10);
        t2 = s.persist(t2);

        Collection<TestIndexed> objects2 = s.find(TestIndexed.class, Conditions.lt("num1", 9));
        assertThat(objects2).isEmpty();
        
        Collection<TestIndexed> objects0 = s.find(TestIndexed.class, Conditions.lt("num1", 13));
        assertThat(objects0).hasSize(2);
        Iterator<TestIndexed> iter = objects0.iterator();
        TestIndexed obj1 = iter.next();
        assertThat(obj1.getId()).isEqualTo(t1.getId());
        TestIndexed obj2 = iter.next();
        assertThat(obj2.getId()).isEqualTo(t2.getId());

        s.delete(t1);
        s.delete(t2);
        
        Collection<TestIndexed> objects3 = s.find(TestIndexed.class, Conditions.lt("num1", 13));
        assertThat(objects3).isEmpty();

        TestIndexed t3 = new TestIndexed("3");
        t3.setName1("test31");
        t3.setNum1(32);
        t3.setBool1(false);
        t3 = s.persist(t3);
        
        TestIndexed t4 = new TestIndexed("4");
        t4 = s.persist(t4);
        t4.setName1("test41");
        t4.setNum1(42);
        t4.setBool1(true);

        Collection<TestIndexed> objects4 = s.find(TestIndexed.class, Conditions.or(Conditions.lt("num1", 30), Conditions.lt("num1", 33)));
        assertThat(objects4).hasSize(1);

        Collection<TestIndexed> objects41 = s.find(TestIndexed.class, Conditions.or(Conditions.lt("num1", 32), Conditions.lt("num1", -1)));
        assertThat(objects41).hasSize(0);

        Collection<TestIndexed> objects5 = s.find(TestIndexed.class, Conditions.or(Conditions.and(Conditions.eq("name1", "test31"), Conditions.lt("num1", 33)), 
                                                                    Conditions.and(Conditions.eq("name1", "test41"), Conditions.lt("num1", 43))));
        assertThat(objects5).hasSize(2);
        
        Collection<TestIndexed> objects6 = s.find(TestIndexed.class, Conditions.or(Conditions.eq("name1", "test34"), 
                                                                     Conditions.and(Conditions.eq("name1", "test41"), Conditions.lt("num1", 43))));
        assertThat(objects6.iterator().next().getId()).isEqualTo("4");
    }

    @Test
    public void testIndexRemoval2() throws InterruptedException {
        RLiveObjectService liveObjectService = redisson.getLiveObjectService();

        TestIndexed myEntity = new TestIndexed("id");
        myEntity.setName1("1");

        liveObjectService.persist(myEntity);

        CountDownLatch latch = new CountDownLatch(1);

        Runnable setterRunnable = () -> {
            while (true) {
                TestIndexed liveEntity = liveObjectService.get(TestIndexed.class, "id");
                liveEntity.setName1("2");
            }
        };
        Runnable getterRunnable = () -> {
            int steps = 1;
            while (true) {
                final TestIndexed liveEntity = liveObjectService.get(TestIndexed.class, "id");
                if (liveEntity.getName1() == null) {
                    System.out.println("IS NULL ON STEP " + steps);
                    latch.countDown();
                }
                steps++;
            }
        };

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            pool.submit(setterRunnable);
            pool.submit(getterRunnable);

            assertThat(latch.await(5, TimeUnit.SECONDS)).isFalse();

            pool.shutdownNow();
        }
    }


    @Test
    public void testFindGe() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestIndexed t1 = new TestIndexed("1");
        t1.setNum1(12);
        t1 = s.persist(t1);
        
        TestIndexed t2 = new TestIndexed("2");
        t2.setNum1(10);
        t2 = s.persist(t2);

        Collection<TestIndexed> objects0 = s.find(TestIndexed.class, Conditions.ge("num1", 10));
        assertThat(objects0).hasSize(2);
        Iterator<TestIndexed> iter = objects0.iterator();
        TestIndexed obj1 = iter.next();
        assertThat(obj1.getId()).isEqualTo(t1.getId());
        TestIndexed obj2 = iter.next();
        assertThat(obj2.getId()).isEqualTo(t2.getId());

        s.delete(t1);
        s.delete(t2);
        
        Collection<TestIndexed> objects3 = s.find(TestIndexed.class, Conditions.ge("num1", 10));
        assertThat(objects3).isEmpty();

        TestIndexed t3 = new TestIndexed("3");
        t3.setName1("test31");
        t3.setNum1(32);
        t3.setBool1(false);
        t3 = s.persist(t3);
        
        TestIndexed t4 = new TestIndexed("4");
        t4 = s.persist(t4);
        t4.setName1("test41");
        t4.setNum1(42);
        t4.setBool1(true);

        Collection<TestIndexed> objects4 = s.find(TestIndexed.class, Conditions.or(Conditions.ge("num1", 42), Conditions.ge("num1", 43)));
        assertThat(objects4).hasSize(1);

        Collection<TestIndexed> objects41 = s.find(TestIndexed.class, Conditions.or(Conditions.ge("num1", 43), Conditions.ge("num1", 45)));
        assertThat(objects41).hasSize(0);

        Collection<TestIndexed> objects5 = s.find(TestIndexed.class, Conditions.or(Conditions.and(Conditions.eq("name1", "test31"), Conditions.ge("num1", 32)), 
                                                                    Conditions.and(Conditions.eq("name1", "test41"), Conditions.ge("num1", 42))));
        assertThat(objects5).hasSize(2);
        
        Collection<TestIndexed> objects6 = s.find(TestIndexed.class, Conditions.or(Conditions.eq("name1", "test34"), 
                                                                     Conditions.and(Conditions.eq("name1", "test41"), Conditions.ge("num1", 42))));
        assertThat(objects6.iterator().next().getId()).isEqualTo("4");
    }

    @Test
    public void testNullValue() {
        TestClass ti = new TestClass("3");
        TestClass liveObject = redisson.getLiveObjectService().merge(ti);

        liveObject.setCode("test");
        liveObject.setCode(null);
        assertThat(liveObject.getCode()).isNull();

        liveObject.setCode("123");
        assertThat(liveObject.getCode()).isEqualTo("123");
    }

    @Test
    public void testFindGt() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestIndexed t1 = new TestIndexed("1");
        t1.setNum1(12);
        t1 = s.persist(t1);

        TestIndexed t2 = new TestIndexed("2");
        t2.setNum1(10);
        t2 = s.persist(t2);

        Collection<TestIndexed> objects0 = s.find(TestIndexed.class, Conditions.gt("num1", 9));
        assertThat(objects0).hasSize(2);
        Iterator<TestIndexed> iter = objects0.iterator();
        TestIndexed obj1 = iter.next();
        assertThat(obj1.getId()).isEqualTo(t1.getId());
        TestIndexed obj2 = iter.next();
        assertThat(obj2.getId()).isEqualTo(t2.getId());

        s.delete(t1);
        s.delete(t2);

        Collection<TestIndexed> objects3 = s.find(TestIndexed.class, Conditions.gt("num1", 9));
        assertThat(objects3).isEmpty();

        TestIndexed t3 = new TestIndexed("3");
        t3.setName1("test31");
        t3.setNum1(32);
        t3.setBool1(false);
        t3 = s.persist(t3);

        TestIndexed t4 = new TestIndexed("4");
        t4 = s.persist(t4);
        t4.setName1("test41");
        t4.setNum1(42);
        t4.setBool1(true);

        Collection<TestIndexed> objects4 = s.find(TestIndexed.class, Conditions.or(Conditions.gt("num1", 40), Conditions.gt("num1", 42)));
        assertThat(objects4).hasSize(1);

        Collection<TestIndexed> objects41 = s.find(TestIndexed.class, Conditions.or(Conditions.gt("num1", 42), Conditions.gt("num1", 45)));
        assertThat(objects41).hasSize(0);

        Collection<TestIndexed> objects5 = s.find(TestIndexed.class, Conditions.or(Conditions.and(Conditions.eq("name1", "test31"), Conditions.gt("num1", 30)),
                                                                    Conditions.and(Conditions.eq("name1", "test41"), Conditions.gt("num1", 40))));
        assertThat(objects5).hasSize(2);

        Collection<TestIndexed> objects6 = s.find(TestIndexed.class, Conditions.or(Conditions.eq("name1", "test34"),
                                                                     Conditions.and(Conditions.eq("name1", "test41"), Conditions.gt("num1", 41))));
        assertThat(objects6.iterator().next().getId()).isEqualTo("4");
    }

    @Test
    public void testCountEq() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestIndexed t1 = new TestIndexed("1");
        t1.setName1("test1");
        t1.setNum1(100);
        t1 = s.persist(t1);

        TestIndexed t2 = new TestIndexed("2");
        t2 = s.persist(t2);
        t2.setName1("test1");
        t2.setObj(t1);
        t2.setNum1(100);

        long ids = s.count(TestIndexed.class, Conditions.eq("name1", "test1"));
        assertThat(ids).isEqualTo(2);

        long ids2 = s.count(TestIndexed.class, Conditions.eq("name1", "test2"));
        assertThat(ids2).isZero();

        long ids3 = s.count(TestIndexed.class, Conditions.eq("num1", 100));
        assertThat(ids3).isEqualTo(2);
    }

    @Test
    public void testPersistInCluster() {
        testInCluster(redisson -> {
            RLiveObjectService liveObjectService = redisson.getLiveObjectService();
            TestIndexed item1 = new TestIndexed("1");
            item1.setName1("name1");
            item1.setName2("name2");
            item1.setNum1(123);

            TestIndexed item2 = new TestIndexed("2");

            liveObjectService.persist(item1, item2);
        });
    }

    @Test
    public void testIndexUpdateCluster() {
        testInCluster(redisson -> {
            RLiveObjectService s = redisson.getLiveObjectService();
            TestIndexed t1 = new TestIndexed("1");
            t1.setName1("test1");
            t1 = s.persist(t1);

            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }

            Collection<TestIndexed> objects0 = s.find(TestIndexed.class, Conditions.eq("name1", "test1"));
            assertThat(objects0.iterator().next().getId()).isEqualTo(t1.getId());
        });
    }

    @Test
    public void testIndexUpdate() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestIndexed t1 = new TestIndexed("1");
        t1.setName1("test1");
        t1 = s.persist(t1);

        Collection<TestIndexed> objects0 = s.find(TestIndexed.class, Conditions.eq("name1", "test1"));
        assertThat(objects0.iterator().next().getId()).isEqualTo(t1.getId());

        t1.setName1("test2");

        Collection<TestIndexed> objects2 = s.find(TestIndexed.class, Conditions.eq("name1", "test1"));
        assertThat(objects2.isEmpty()).isTrue();
        Collection<TestIndexed> objects3 = s.find(TestIndexed.class, Conditions.eq("name1", "test2"));
        assertThat(objects3.iterator().next().getId()).isEqualTo(t1.getId());
    }

    @Test
    public void testIndexUpdatePrimitive() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestIndexed t1 = new TestIndexed("1");
        t1.setNum2(11);
        t1 = s.persist(t1);

        Collection<TestIndexed> objects0 = s.find(TestIndexed.class, Conditions.eq("num2", 11));
        assertThat(objects0.iterator().next().getId()).isEqualTo(t1.getId());

        t1.setNum2(12);

        Collection<TestIndexed> objects01 = s.find(TestIndexed.class, Conditions.eq("num2", 11));
        assertThat(objects01).isEmpty();
        Collection<TestIndexed> objects1 = s.find(TestIndexed.class, Conditions.eq("num2", 12));
        assertThat(objects1.iterator().next().getId()).isEqualTo(t1.getId());
    }

    @Test
    public void testIndexUpdate2() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestIndexed t1 = new TestIndexed("1");
        t1.setName1("test1");
        t1 = s.persist(t1);

        TestIndexed t2 = new TestIndexed("2");
        t2.setName1("test2");
        t2 = s.persist(t2);
        t1.setObj(t2);

        TestIndexed t3 = new TestIndexed("3");
        t3.setName1("test3");
        t3 = s.persist(t3);
        t1.setObj(t3);
    }

    @Test
    public void testFindEq() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestIndexed t1 = new TestIndexed("1");
        t1.setName1("test1");
        t1 = s.persist(t1);

        TestIndexed t2 = new TestIndexed("2");
        t2 = s.persist(t2);
        t2.setName1("test1");
        t2.setObj(t1);

        Collection<TestIndexed> objects0 = s.find(TestIndexed.class, Conditions.eq("obj", t1.getId()));
        assertThat(objects0.iterator().next().getId()).isEqualTo(t2.getId());

        t2.setObj(null);
        Collection<TestIndexed> objects01 = s.find(TestIndexed.class, Conditions.eq("obj", t1.getId()));
        assertThat(objects01).isEmpty();

        Collection<TestIndexed> objects1 = s.find(TestIndexed.class, Conditions.eq("name1", "test1"));
        assertThat(objects1).hasSize(2);

        Collection<TestIndexed> objects2 = s.find(TestIndexed.class, Conditions.eq("name3", "test2"));
        assertThat(objects2).isEmpty();

        s.delete(t1);
        s.delete(t2);

        Collection<TestIndexed> objects3 = s.find(TestIndexed.class, Conditions.eq("name1", "test1"));
        assertThat(objects3).isEmpty();

        TestIndexed t3 = new TestIndexed("3");
        t3.setName1("test31");
        t3.setNum1(32);
        t3.setBool1(false);
        t3 = s.persist(t3);

        TestIndexed t4 = new TestIndexed("4");
        t4 = s.persist(t4);
        t4.setName1("test41");
        t4.setNum1(42);
        t4.setBool1(true);

        Collection<TestIndexed> objects4 = s.find(TestIndexed.class, Conditions.or(Conditions.eq("name1", "test31"), Conditions.eq("name1", "test41")));
        assertThat(objects4).hasSize(2);

        Collection<TestIndexed> objects41 = s.find(TestIndexed.class, Conditions.in("name1", "test31", "test41"));
        assertThat(objects41).hasSize(2);

        Collection<TestIndexed> objects5 = s.find(TestIndexed.class, Conditions.or(Conditions.and(Conditions.eq("name1", "test31"), Conditions.eq("num1", 32)),
                                                                    Conditions.and(Conditions.eq("name1", "test41"), Conditions.eq("num1", 42))));
        assertThat(objects5).hasSize(2);

        Collection<TestIndexed> objects6 = s.find(TestIndexed.class, Conditions.or(Conditions.eq("name1", "test34"),
                                                                     Conditions.and(Conditions.eq("name1", "test41"), Conditions.eq("num1", 42))));
        assertThat(objects6.iterator().next().getId()).isEqualTo("4");

        Collection<TestIndexed> objects7 = s.find(TestIndexed.class, Conditions.eq("bool1", true));
        assertThat(objects7.iterator().next().getId()).isEqualTo("4");

        Collection<TestIndexed> objects8 = s.find(TestIndexed.class, Conditions.and(Conditions.in("name1", "test31", "test30"),
                Conditions.eq("bool1", true)));
        assertThat(objects8).isEmpty();
    }

    @Test
    public void testTransient() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestREntity t = new TestREntity("1");
        t = s.persist(t);

        DefaultNamingScheme scheme = new DefaultNamingScheme(redisson.getConfig().getCodec());

        t.setMyClass(new MyClass("111"));
        assertEquals("111", t.getMyClass().getValue());

        assertThat(redisson.getMap(scheme.getName(TestREntity.class, "3333")).get("myClass")).isNull();
    }

    @Test
    public void testBasics() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestREntity t = new TestREntity("1");
        t = s.persist(t);
        assertEquals("1", t.getName());

        DefaultNamingScheme scheme = new DefaultNamingScheme(redisson.getConfig().getCodec());
        assertTrue(redisson.getMap(scheme.getName(TestREntity.class, "1")).isExists());
        t.setName("3333");

        assertEquals("3333", t.getName());
        assertTrue(redisson.getMap(scheme.getName(TestREntity.class, "3333")).isExists());
        t.setValue("111");
        assertEquals("111", t.getValue());
        assertTrue(redisson.getMap(scheme.getName(TestREntity.class, "3333")).isExists());
        assertTrue(!redisson.getMap(scheme.getName(TestREntity.class, "1")).isExists());
        assertEquals("111", redisson.getMap(scheme.getName(TestREntity.class, "3333")).get("value"));

//        ((RLiveObject) t).getLiveObjectLiveMap().put("value", "555");
//        assertEquals("555", redisson.getMap(REntity.DefaultNamingScheme.INSTANCE.getName(TestREntity.class, "name", "3333")).get("value"));
//        assertEquals("3333", ((RObject) t).getName());//field access takes priority over the implemented interface.
    }

    @Test
    public void testLiveObjectWithCollection() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestREntityWithMap t = new TestREntityWithMap("2");
        t = s.persist(t);
        RMap<String, String> map = redisson.<String, String>getMap("testMap");
        t.setValue(map);
        map.put("field", "123");

        TestREntityWithMap t2 = s.get(TestREntityWithMap.class, "2");

        assertEquals("123", t2.getValue().get("field"));

        TestREntityWithMap t3 = s.get(TestREntityWithMap.class, "2");
        t3.getValue().put("field", "333");

        t3 = s.get(TestREntityWithMap.class, "2");
        assertEquals("333", t3.getValue().get("field"));

        HashMap<String, String> map2 = new HashMap<>();
        map2.put("field", "hello");
        t.setValue(map2);

        t3 = s.get(TestREntityWithMap.class, "2");
        assertEquals("hello", t3.getValue().get("field"));
    }

    @Test
    public void testLiveObjectWithRObject() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestREntityWithRMap t = new TestREntityWithRMap("2");
        t = s.persist(t);

        RMap<String, String> map = redisson.<String, String>getMap("testMap");
        t.setValue(map);
        map.put("field", "123");
        assertEquals("123",
                s.<TestREntityWithRMap>get(TestREntityWithRMap.class, "2")
                .getValue().get("field"));
        t = s.get(TestREntityWithRMap.class, "2");
        t.getValue().put("field", "333");
        assertEquals("333",
                s.<TestREntityWithRMap>get(TestREntityWithRMap.class, "2")
                .getValue().get("field"));
    }

    @Test
    public void testLiveObjectWithNestedLiveObjectAsId() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestREntity t1 = new TestREntity("1");
        t1 = s.persist(t1);

        try {
            s.persist(new TestREntityIdNested(t1));
            fail("Should not be here");
        } catch (Exception e) {
            assertEquals("Field with RId annotation cannot be a type of which class is annotated with REntity.", e.getMessage());
        }
    }

    @Test
    public void testLiveObjectWithNestedLiveObjectAsValue() throws Exception {
        RLiveObjectService s = redisson.getLiveObjectService();

        TestREntityWithRMap t1 = new TestREntityWithRMap("111");
        t1 = s.persist(t1);

        TestREntityValueNested t2 = new TestREntityValueNested("122");
        t2 = s.persist(t2);

        RMap<String, String> map = redisson.<String, String>getMap("32123");
        t2.setValue(t1);
        t2.getValue().setValue(map);
        map.put("field", "123");
        assertEquals("123",
                s.get(TestREntityWithRMap.class, "111")
                .getValue().get("field"));
        assertEquals("123",
                s.get(TestREntityValueNested.class, "122")
                .getValue().getValue().get("field"));
    }

    @REntity
    public static class TestClass {

        private String value;
        private String code;
        @RCascade(RCascadeType.ALL)
        private Object content;

        @RId(generator = UUIDGenerator.class)
        private Serializable id;

        private Map<String, String> values = new HashMap<>();

        public TestClass() {
        }

        public TestClass(Serializable id) {
            this.id = id;
        }

        public Serializable getId() {
            return id;
        }

        public String getValue() {
            return value;
        }

        public void setValue(String value) {
            this.value = value;
        }

        public String getCode() {
            return code;
        }

        public void setCode(String code) {
            this.code = code;
        }

        public Object getContent() {
            return content;
        }

        public void setContent(Object content) {
            this.content = content;
        }

        @RFieldAccessor
        public <T> void set(String field, T value) {
        }

        @RFieldAccessor
        public <T> T get(String field) {
            return null;
        }

        public void addEntry(String key, String value) {
            values.put(key, value);
        }

        public void setValues(Map<String, String> values) {
            this.values = values;
        }
        public Map<String, String> getValues() {
            return values;
        }

        @Override
        public boolean equals(Object obj) {
            if (obj == null || !(obj instanceof TestClass) || !this.getClass().equals(obj.getClass())) {
                return false;
            }
            TestClass o = (TestClass) obj;
            return Objects.equals(this.id, o.id)
                    && Objects.equals(this.code, o.code)
                    && Objects.equals(this.value, o.value)
                    && Objects.equals(this.content, o.content);
        }

        @Override
        public int hashCode() {
            int hash = 3;
            hash = 23 * hash + Objects.hashCode(this.value);
            hash = 23 * hash + Objects.hashCode(this.code);
            hash = 23 * hash + Objects.hashCode(this.id);
            hash = 23 * hash + Objects.hashCode(this.content);
            return hash;
        }

    }

    public static class ObjectId implements Serializable {

        private int id;

        public ObjectId() {
        }

        public ObjectId(int id) {
            this.id = id;
        }

        @Override
        public boolean equals(Object obj) {
            if (!(obj instanceof ObjectId)) {
                return false;
            }
            return id == ((ObjectId) obj).id;
        }

        @Override
        public int hashCode() {
            int hash = 3;
            hash = 11 * hash + this.id;
            return hash;
        }

        public void setId(int id) {
            this.id = id;
        }

        public int getId() {
            return id;
        }

        @Override
        public String toString() {
            return "" + id;
        }

    }

    @Test
    public void testSerializerable() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClass t = new TestClass("55555");
        t = service.persist(t);
        assertTrue(Objects.equals("55555", t.getId()));

        t = new TestClass(90909l);
        t = service.persist(t);
        assertTrue(Objects.equals(90909l, t.getId()));

        t = new TestClass(90909);
        t = service.persist(t);
        assertTrue(Objects.equals(90909, t.getId()));

        t = new TestClass(new ObjectId(9090909));
        t = service.persist(t);
        assertTrue(Objects.equals(new ObjectId(9090909), t.getId()));

        t = new TestClass(Byte.valueOf("0"));
        t = service.persist(t);
        assertEquals(Byte.valueOf("0"), Byte.valueOf(t.getId().toString()));

        t = new TestClass((byte)90);
        assertEquals((byte) 90, Byte.parseByte(t.getId().toString()));

        t = new TestClass((Serializable)Arrays.asList(1, 2, 3, 4));
        t = service.persist(t);
        List<Integer> l = new ArrayList();
        l.addAll(Arrays.asList(1, 2, 3, 4));
        assertTrue(l.removeAll((List) t.getId()));
        assertTrue(l.isEmpty());

        try {
            t = new TestClass(new int[]{1, 2, 3, 4, 5});
            t = service.persist(t);
            fail("Should not be here");
        } catch (Exception e) {
            assertEquals("RId value cannot be an array.", e.getMessage());
        }

        try {
            t = new TestClass(new byte[]{1, 2, 3, 4, 5});
            t = service.persist(t);
            fail("Should not be here");
        } catch (Exception e) {
            assertEquals("RId value cannot be an array.", e.getMessage());
        }
    }

    @Test
    public void testMergeList() {
        Customer customer = new Customer("12");
        Order order = new Order(customer);
        customer.getOrders().add(order);
        Order order2 = new Order(customer);
        customer.getOrders().add(order2);

        redisson.getLiveObjectService().merge(customer);

        Customer mergedCustomer = redisson.getLiveObjectService().get(Customer.class, "12");
        assertThat(mergedCustomer.getOrders().size()).isEqualTo(2);
        for (Order orderElement : mergedCustomer.getOrders()) {
            assertThat(orderElement.getId()).isNotNull();
            assertThat(orderElement.getCustomer().getId()).isEqualTo("12");
        }

        try {
            redisson.getLiveObjectService().persist(customer);
            fail("Should not be here");
        } catch (Exception e) {
            assertEquals("This REntity already exists.", e.getMessage());
        }
    }


    @Test
    public void testPersistList() {
        Customer customer = new Customer("12");
        Order order = new Order(customer);
        customer.getOrders().add(order);
        Order order2 = new Order(customer);
        customer.getOrders().add(order2);

        redisson.getLiveObjectService().persist(customer);

        customer = redisson.getLiveObjectService().get(Customer.class, "12");
        assertThat(customer.getOrders().size()).isEqualTo(2);
        for (Order orderElement : customer.getOrders()) {
            assertThat(orderElement.getId()).isNotNull();
            assertThat(orderElement.getCustomer().getId()).isEqualTo("12");
        }
    }

    @Test
    public void testPersist() {
        RLiveObjectService service = redisson.getLiveObjectService();

        TestClass ts = new TestClass(new ObjectId(100));
        ts.setValue("VALUE");
        ts.setContent(new TestREntity("123"));
        ts.addEntry("1", "2");
        TestClass persisted = service.persist(ts);

        assertEquals(3, redisson.getKeys().count());
        assertEquals(1, persisted.getValues().size());
        assertEquals("123", ((TestREntity)persisted.getContent()).getName());
        assertEquals(new ObjectId(100), persisted.getId());
        assertEquals("VALUE", persisted.getValue());
        try {
            service.persist(ts);
            fail("Should not be here");
        } catch (Exception e) {
            assertEquals("This REntity already exists.", e.getMessage());
        }
    }

    @Test
    public void testMerge() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClass ts = new TestClass(new ObjectId(100));
        ts.setValue("VALUE");
        TestClass merged = service.merge(ts);
        assertEquals(new ObjectId(100), merged.getId());
        assertEquals("VALUE", merged.getValue());
        try {
            service.persist(ts);
            fail("Should not be here");
        } catch (Exception e) {
            assertEquals("This REntity already exists.", e.getMessage());
        }
        ts = new TestClass(new ObjectId(100));
        ts.setCode("CODE");
        merged = service.merge(ts);
        assertNull(ts.getValue());
        assertEquals("VALUE", merged.getValue());
        assertEquals("CODE", merged.getCode());
    }

    @Test
    public void testDetach() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClass ts = new TestClass(new ObjectId(100));
        ts.setValue("VALUE");
        ts.setCode("CODE");
        TestClass merged = service.merge(ts);
        assertEquals("VALUE", merged.getValue());
        assertEquals("CODE", merged.getCode());
        TestClass detach = service.detach(merged);
        assertEquals(ts, detach);
    }

    @Test
    public void testIsPhantom() {
        RLiveObjectService service = redisson.getLiveObjectService();
        assertFalse(service.isExists(new Object()));
        TestClass ts = new TestClass(new ObjectId(100));
        assertFalse(service.isExists(service.get(TestClass.class, new ObjectId(100))));
        assertFalse(service.isExists(ts));
        ts.setValue("VALUE");
        ts.setCode("CODE");
        TestClass persisted = service.persist(ts);
        assertTrue(service.isExists(service.get(TestClass.class, new ObjectId(100))));
        assertFalse(service.isExists(ts));
        assertTrue(service.isExists(persisted));
    }

    @Test
    public void testIsLiveObject() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClass ts = new TestClass(new ObjectId(100));
        assertFalse(service.isLiveObject(ts));
        TestClass persisted = service.persist(ts);
        assertFalse(service.isLiveObject(ts));
        assertTrue(service.isLiveObject(persisted));
    }

    @Test
    public void testAsLiveObject() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClass instance = new TestClass(new ObjectId(100));
        instance = service.persist(instance);

        RLiveObject liveObject = service.asLiveObject(instance);
        assertEquals(new ObjectId(100), liveObject.getLiveObjectId());
        try {
            service.asLiveObject(new Object());
            fail("Should not be here");
        } catch (Exception e) {
            assertTrue(e instanceof ClassCastException);
        }
    }

    @Test
    public void testClassRegistration() {
        RLiveObjectService service = redisson.getLiveObjectService();
        service.registerClass(TestClass.class);
        assertTrue(service.isClassRegistered(TestClass.class));
        RLiveObjectService newService = redisson.getLiveObjectService();
        assertTrue(newService.isClassRegistered(TestClass.class));
        RedissonClient newRedisson = Redisson.create(redisson.getConfig());
        assertFalse(newRedisson.getLiveObjectService().isClassRegistered(TestClass.class));
        newRedisson.shutdown(1, 5, TimeUnit.SECONDS);
    }

    @Test
    public void testClassUnRegistration() {
        RLiveObjectService service = redisson.getLiveObjectService();
        service.registerClass(TestClass.class);
        assertTrue(service.isClassRegistered(TestClass.class));
        RLiveObjectService newService = redisson.getLiveObjectService();
        RedissonClient newRedisson = Redisson.create(redisson.getConfig());
        newRedisson.getLiveObjectService().registerClass(TestClass.class);
        newService.unregisterClass(TestClass.class);
        assertFalse(service.isClassRegistered(TestClass.class));
        assertFalse(newService.isClassRegistered(TestClass.class));
        assertTrue(newRedisson.getLiveObjectService().isClassRegistered(TestClass.class));
        assertFalse(service.isClassRegistered(TestClass.class));
        assertFalse(newService.isClassRegistered(TestClass.class));
        newRedisson.shutdown(1, 5, TimeUnit.SECONDS);
    }

    @Test
    public void testGet() {
        RLiveObjectService service = redisson.getLiveObjectService();
        assertNull(service.get(TestClass.class, new ObjectId(100)));
        TestClass ts = new TestClass(new ObjectId(100));
        TestClass persisted = service.persist(ts);
        assertNotNull(service.get(TestClass.class, new ObjectId(100)));
        persisted.setCode("CODE");
        assertNotNull(service.get(TestClass.class, new ObjectId(100)));
        assertThat(service.get(TestClass.class, new ObjectId(101))).isNull();
    }

    @Test
    public void testRemoveByInstance() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClass ts = new TestClass(new ObjectId(100));
        ts.setCode("CODE");
        TestClass persisted = service.persist(ts);
        assertTrue(service.isExists(persisted));
        service.delete(persisted);
        assertFalse(service.isExists(persisted));
    }

    @Test
    public void testRemoveById() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClass ts = new TestClass(new ObjectId(100));
        ts.setCode("CODE");
        TestClass persisted = service.persist(ts);
        assertTrue(service.isExists(persisted));
        assertThat(service.delete(TestClass.class, new ObjectId(100))).isEqualTo(1);
        assertFalse(service.isExists(persisted));
    }

    @REntity
    public static class TestClassID1 {

        @RId(generator = LongGenerator.class)
        private Long name;

        public TestClassID1() {
        }

        public TestClassID1(Long name) {
            this.name = name;
        }

        public Long getName() {
            return name;
        }

    }

    @REntity
    public static class TestClassID2 {

        @RId(generator = LongGenerator.class)
        private Long name;

        public TestClassID2() {
        }

        public TestClassID2(Long name) {
            this.name = name;
        }

        public Long getName() {
            return name;
        }

    }

    @Test
    public void testCreate() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClass ts = new TestClass();
        ts = service.persist(ts);
        UUID uuid = UUID.fromString(ts.getId().toString());
        assertEquals(4, uuid.version());

        TestClassID1 tc1 = new TestClassID1();
        tc1 = service.persist(tc1);
        assertEquals(Long.valueOf(1), tc1.getName());
        TestClassID2 tc2 = new TestClassID2();
        tc2 = service.persist(tc2);
        assertEquals(Long.valueOf(1), tc2.getName());
    }

    @REntity
    public static class TestIndexed1 implements Serializable {

        @RId
        String id;

        List<String> keywords = new ArrayList<>();

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public List<String> getKeywords() {
            return keywords;
        }

        public void setKeywords(List<String> keywords) {
            this.keywords = keywords;
        }
    }

    @Test
    public void testFindIds() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestIndexed1 t1 = new TestIndexed1();
        t1.setId("1");
        t1.setKeywords(Collections.singletonList("132323"));
        TestIndexed1 t2 = new TestIndexed1();
        t2.setId("2");
        t2.setKeywords(Collections.singletonList("fjdklj"));
        s.persist(t1, t2);

        Iterable<String> ids = s.findIds(TestIndexed1.class);
        assertThat(ids).containsExactlyInAnyOrder("1", "2");
    }

    @Test
    public void testFindIdsPagination() {
        RLiveObjectService s = redisson.getLiveObjectService();
        int count = 25;
        List<TestIndexed1> entities = new ArrayList<>();
        List<String> expectedIds = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            TestIndexed1 t = new TestIndexed1();
            t.setId("pg-" + i);
            entities.add(t);
            expectedIds.add("pg-" + i);
        }
        s.persist(entities.toArray(new TestIndexed1[0]));

        Iterable<String> ids = s.findIds(TestIndexed1.class);
        assertThat(ids).containsExactlyInAnyOrderElementsOf(expectedIds);
    }

    @Test
    public void testMergeList2() {
        RLiveObjectService s = redisson.getLiveObjectService();
        TestIndexed1 t1 = new TestIndexed1();
        t1.setId("1");
        List<String> ws = new ArrayList<>();
        ws.add("word1");
        ws.add("word2");
        t1.setKeywords(ws);
        s.persist(t1);

        List<String> ws2 = new ArrayList<>();
        ws2.add("word3");
        t1.setKeywords(ws2);
        s.merge(t1);
        assertThat(t1.getKeywords()).containsExactly("word3");

        t1 = s.get(TestIndexed1.class, "1");
        assertThat(t1.getKeywords()).containsExactly("word3");
    }

    @Test
    public void testTransformation() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClass ts = new TestClass();
        ts = service.persist(ts);

        HashMap<String, String> m = new HashMap<>();
        ts.setContent(m);
        assertFalse(HashMap.class.isAssignableFrom(ts.getContent().getClass()));
        assertTrue(RMap.class.isAssignableFrom(ts.getContent().getClass()));

        HashSet<String> s = new HashSet<>();
        ts.setContent(s);
        assertFalse(HashSet.class.isAssignableFrom(ts.getContent().getClass()));
        assertTrue(RSet.class.isAssignableFrom(ts.getContent().getClass()));

        TreeSet<String> ss = new TreeSet<>();
        ts.setContent(ss);
        assertFalse(TreeSet.class.isAssignableFrom(ts.getContent().getClass()));
        assertTrue(RSortedSet.class.isAssignableFrom(ts.getContent().getClass()));

        ArrayList<String> al = new ArrayList<>();
        ts.setContent(al);
        assertFalse(ArrayList.class.isAssignableFrom(ts.getContent().getClass()));
        assertTrue(RList.class.isAssignableFrom(ts.getContent().getClass()));

        ConcurrentHashMap<String, String> chm = new ConcurrentHashMap<>();
        ts.setContent(chm);
        assertFalse(ConcurrentHashMap.class.isAssignableFrom(ts.getContent().getClass()));
        assertTrue(RMap.class.isAssignableFrom(ts.getContent().getClass()));

        ArrayBlockingQueue<String> abq = new ArrayBlockingQueue<>(10);
        ts.setContent(abq);
        assertFalse(ArrayBlockingQueue.class.isAssignableFrom(ts.getContent().getClass()));
        assertTrue(RBlockingQueue.class.isAssignableFrom(ts.getContent().getClass()));

        ConcurrentLinkedQueue<String> clq = new ConcurrentLinkedQueue<>();
        ts.setContent(clq);
        assertFalse(ConcurrentLinkedQueue.class.isAssignableFrom(ts.getContent().getClass()));
        assertTrue(RQueue.class.isAssignableFrom(ts.getContent().getClass()));

        LinkedBlockingDeque<String> lbdq = new LinkedBlockingDeque<>();
        ts.setContent(lbdq);
        assertFalse(LinkedBlockingDeque.class.isAssignableFrom(ts.getContent().getClass()));
        assertTrue(RBlockingDeque.class.isAssignableFrom(ts.getContent().getClass()));

        LinkedList<String> ll = new LinkedList<>();
        ts.setContent(ll);
        assertFalse(LinkedList.class.isAssignableFrom(ts.getContent().getClass()));
        assertTrue(RDeque.class.isAssignableFrom(ts.getContent().getClass()));

    }

    @REntity(fieldTransformation = REntity.TransformationMode.IMPLEMENTATION_BASED)
    public static class TestClassNoTransformation {

        private String value;
        private String code;
        private Object content;
        private HashMap<String, Integer> counts;
        private ArrayList<String> labels;
        private RMap<String, Integer> sharedCounts;

        @RObjectField(codec = JsonJacksonCodec.class)
        private Map<String, Integer> encodedCounts;

        @RCascade(RCascadeType.ALL)
        private List<Order> orders;

        @RId(generator = UUIDGenerator.class)
        private Serializable id;

        public TestClassNoTransformation() {
        }
        
        public TestClassNoTransformation(Serializable id) {
            this.id = id;
        }

        public ArrayList<String> getLabels() {
            return labels;
        }

        public void setLabels(ArrayList<String> labels) {
            this.labels = labels;
        }

        public HashMap<String, Integer> getCounts() {
            return counts;
        }

        public void setCounts(HashMap<String, Integer> counts) {
            this.counts = counts;
        }

        public RMap<String, Integer> getSharedCounts() {
            return sharedCounts;
        }

        public Map<String, Integer> getEncodedCounts() {
            return encodedCounts;
        }

        public List<Order> getOrders() {
            return orders;
        }

        public Serializable getId() {
            return id;
        }

        public String getValue() {
            return value;
        }

        public void setValue(String value) {
            this.value = value;
        }

        public String getCode() {
            return code;
        }

        public void setCode(String code) {
            this.code = code;
        }

        public Object getContent() {
            return content;
        }

        public void setContent(Object content) {
            this.content = content;
        }

        @Override
        public boolean equals(Object obj) {
            if (obj == null || !(obj instanceof TestClass) || !this.getClass().equals(obj.getClass())) {
                return false;
            }
            TestClass o = (TestClass) obj;
            return Objects.equals(this.id, o.id)
                    && Objects.equals(this.code, o.code)
                    && Objects.equals(this.value, o.value)
                    && Objects.equals(this.content, o.content);
        }

        @Override
        public int hashCode() {
            int hash = 3;
            hash = 33 * hash + Objects.hashCode(this.value);
            hash = 33 * hash + Objects.hashCode(this.code);
            hash = 33 * hash + Objects.hashCode(this.id);
            hash = 33 * hash + Objects.hashCode(this.content);
            return hash;
        }

    }

    @REntity(fieldTransformation = REntity.TransformationMode.IMPLEMENTATION_BASED)
    public static class CollectionEntity {
        @RId
        private String id;
        private Map<String, Integer> counts;
        private List<Order> orders;
        private List<String> names;
        private Set<String> roles;
        private HashMap<String, Integer> totals;
        private ArrayList<Order> linkedOrders;

        @RIndex
        private List<String> tags;

        public String getId() {
            return id;
        }

        public Map<String, Integer> getCounts() {
            return counts;
        }

        public void setCounts(Map<String, Integer> counts) {
            this.counts = counts;
        }

        public List<Order> getOrders() {
            return orders;
        }

        public void setOrders(List<Order> orders) {
            this.orders = orders;
        }

        public Map<String, Integer> getTotals() {
            return totals;
        }

        public List<Order> getLinkedOrders() {
            return linkedOrders;
        }

        public List<String> getNames() {
            return names;
        }

        public void setNames(List<String> names) {
            this.names = names;
        }

        public Set<String> getRoles() {
            return roles;
        }

        public void setRoles(Set<String> roles) {
            this.roles = roles;
        }

        public List<String> getTags() {
            return tags;
        }

        public void setTags(List<String> tags) {
            this.tags = tags;
        }
    }

    @Test
    public void testImplementationBasedGetterType() {
        RLiveObjectService service = redisson.getLiveObjectService();
        CollectionEntity entity = new CollectionEntity();
        entity.id = "getter";
        Order order = service.persist(new Order());
        entity.totals = new HashMap<>(Map.of("a", 1));
        entity.linkedOrders = new ArrayList<>(List.of(order));
        CollectionEntity attached = service.persist(entity);
        attached.getTotals().put("b", 2);
        assertThat(service.get(CollectionEntity.class, entity.id).getTotals()).containsEntry("b", 2);
        assertThat(attached.getLinkedOrders().get(0).getId()).isEqualTo(order.getId());

        entity.totals.clear();
        entity.linkedOrders.clear();
        service.merge(entity);
        assertThat(attached.getTotals()).isInstanceOf(RMap.class).isEmpty();
        assertThat(attached.getLinkedOrders()).isInstanceOf(RList.class).isEmpty();

        CollectionEntity empty = new CollectionEntity();
        empty.id = "lazy";
        assertThat(service.persist(empty).getTotals()).isInstanceOf(RMap.class).isEmpty();
    }

    @Test
    public void testImplementationBasedSetter() {
        RLiveObjectService service = redisson.getLiveObjectService();
        CollectionEntity entity = new CollectionEntity();
        entity.id = "setter";
        CollectionEntity attached = service.persist(entity);
        Order order = service.persist(new Order());
        attached.setOrders(new ArrayList<>(List.of(order)));
        attached.setCounts(new HashMap<>(Map.of("a", 1)));
        assertCollectionLinks(service, attached, order);

        // LinkedList is also a Deque, but getOrders() can only return a List.
        attached.setOrders(new LinkedList<>(List.of(order)));
        assertThat(attached.getOrders()).isInstanceOf(RList.class).hasSize(1);
    }

    @Test
    public void testImplementationBasedBatch() {
        RLiveObjectService service = redisson.getLiveObjectService();
        CollectionEntity first = new CollectionEntity();
        first.id = "first";
        CollectionEntity second = new CollectionEntity();
        second.id = "second";
        Order order = service.persist(new Order());
        first.orders = new ArrayList<>(List.of(order));
        first.counts = new HashMap<>(Map.of("a", 1));
        assertCollectionLinks(service, service.persist(first, second).get(0), order);

        Order replacement = service.persist(new Order());
        first.orders = new ArrayList<>(List.of(replacement));
        assertCollectionLinks(service, service.merge(first, second).get(0), replacement);
    }

    private void assertCollectionLinks(RLiveObjectService service, CollectionEntity attached, Order order) {
        assertThat(attached.getOrders()).hasSize(1);
        assertThat(attached.getOrders().get(0)).isInstanceOf(RLiveObject.class);
        assertThat(attached.getOrders().get(0).getId()).isEqualTo(order.getId());
        assertThat(attached.getCounts()).isInstanceOf(HashMap.class).containsExactlyEntriesOf(Map.of("a", 1));
        attached.getCounts().put("b", 2);
        assertThat(service.get(CollectionEntity.class, attached.getId()).getCounts()).containsOnlyKeys("a");
    }

    @Test
    public void testImplementationBasedPlainSetterAndBatch() {
        RLiveObjectService service = redisson.getLiveObjectService();
        CollectionEntity first = new CollectionEntity();
        first.id = "plain";
        first.names = new ArrayList<>(List.of("one"));
        first.roles = new HashSet<>(Set.of("reader"));
        CollectionEntity second = new CollectionEntity();
        second.id = "other";
        CollectionEntity attached = service.persist(first, second).get(0);
        assertThat(attached.getNames()).isInstanceOf(ArrayList.class).containsExactly("one");
        assertThat(attached.getRoles()).isInstanceOf(HashSet.class).containsExactly("reader");

        attached.setNames(new ArrayList<>(List.of("two")));
        attached.setRoles(new HashSet<>(Set.of("writer")));
        attached.getNames().clear();
        attached.getRoles().clear();
        assertThat(attached.getNames()).containsExactly("two");
        assertThat(attached.getRoles()).containsExactly("writer");

        service.merge(first, second);
        assertThat(attached.getNames()).isInstanceOf(ArrayList.class).containsExactly("one");
        assertThat(attached.getRoles()).isInstanceOf(HashSet.class).containsExactly("reader");
    }

    @Test
    public void testImplementationBasedMapReferences() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClassNoTransformation attached = service.persist(new TestClassNoTransformation("references"));
        Order order = service.persist(new Order());
        attached.setContent(new HashMap<>(Map.of("order", order)));
        assertThat(attached.getContent()).isInstanceOf(RMap.class);
        Map<?, ?> values = (Map<?, ?>) attached.getContent();
        assertThat(((Order) values.get("order")).getId()).isEqualTo(order.getId());

        attached.setContent(new HashMap<>(Map.of(order, "key")));
        Map<?, ?> keys = (Map<?, ?>) attached.getContent();
        assertThat(((Order) keys.keySet().iterator().next()).getId()).isEqualTo(order.getId());
    }

    @Test
    public void testImplementationBasedObjectGetter() {
        RLiveObjectService service = redisson.getLiveObjectService();
        Order first = service.persist(new Order());
        TestClassNoTransformation entity = new TestClassNoTransformation("object");
        entity.setContent(new ArrayList<>(List.of(first)));
        service.persist(entity);
        TestClassNoTransformation loaded = service.get(TestClassNoTransformation.class, "object");
        assertThat(loaded.getContent()).isInstanceOf(RList.class);
        assertThat(((Order) ((List<?>) loaded.getContent()).get(0)).getId()).isEqualTo(first.getId());

        Order replacement = service.persist(new Order());
        entity.setContent(new HashMap<>(Map.of("order", replacement)));
        service.merge(entity);
        assertThat(loaded.getContent()).isInstanceOf(RMap.class);
        assertThat(((Order) ((Map<?, ?>) loaded.getContent()).get("order")).getId()).isEqualTo(replacement.getId());
    }

    @REntity(fieldTransformation = REntity.TransformationMode.IMPLEMENTATION_BASED)
    public static class GenericEntity<T> {
        @RId
        private String id;
        private T data;

        public T getData() {
            return data;
        }

        public void setData(T data) {
            this.data = data;
        }
    }

    @Test
    public void testImplementationBasedGenericGetter() {
        RLiveObjectService service = redisson.getLiveObjectService();
        GenericEntity<List<Order>> entity = new GenericEntity<>();
        entity.id = "generic";
        Order order = service.persist(new Order());
        entity.setData(new ArrayList<>(List.of(order)));
        GenericEntity<List<Order>> attached = service.persist(entity);
        assertThat(attached.getData()).isInstanceOf(RList.class);
        assertThat(attached.getData().get(0).getId()).isEqualTo(order.getId());
        entity.setData(new ArrayList<>());
        service.merge(entity);
        assertThat(attached.getData()).isInstanceOf(RList.class).isEmpty();
    }

    @REntity
    public static class ItemsEntity {
        @RId
        private String id;
        private Collection<String> items;

        public Collection<String> getItems() {
            return items;
        }

        public void setItems(Collection<String> items) {
            this.items = items;
        }
    }

    @Test
    public void testUnsupportedCollectionDoesNotReplaceExistingValue() {
        RLiveObjectService service = redisson.getLiveObjectService();
        ItemsEntity entity = new ItemsEntity();
        entity.id = "items";
        entity.items = new ArrayList<>(List.of("original"));
        ItemsEntity attached = service.persist(entity);
        Map<Integer, String> values = new HashMap<>();
        values.put(1, "new");
        assertThrows(IllegalArgumentException.class, () -> attached.setItems(values.values()));
        assertThat(service.get(ItemsEntity.class, entity.id).getItems()).containsExactly("original");
        entity.items = values.values();
        // Bean copy invokes the setter reflectively and wraps its exception.
        assertThatThrownBy(() -> service.merge(entity))
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("Unsupported collection type " + values.values().getClass().getName() + " for field items");
        assertThat(service.get(ItemsEntity.class, entity.id).getItems()).containsExactly("original");
        entity.id = "newItems";
        assertThatThrownBy(() -> service.persist(entity))
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("Unsupported collection type " + values.values().getClass().getName() + " for field items");
    }

    @Test
    public void testImplementationBasedLiveReferences() {
        RLiveObjectService service = redisson.getLiveObjectService();
        Order first = service.persist(new Order());
        Order second = service.persist(new Order());
        CollectionEntity entity = new CollectionEntity();
        entity.id = "links";
        entity.orders = new ArrayList<>(List.of(first));
        service.persist(entity);
        CollectionEntity loaded = service.get(CollectionEntity.class, entity.id);
        assertThat(loaded.getOrders().get(0)).isInstanceOf(RLiveObject.class);
        assertThat(loaded.getOrders().get(0).getId()).isEqualTo(first.getId());

        entity.orders = new ArrayList<>(List.of(second));
        service.merge(entity);
        assertThat(loaded.getOrders()).hasSize(1);
        assertThat(loaded.getOrders().get(0).getId()).isEqualTo(second.getId());
    }

    @Test
    public void testImplementationBasedCollectionIndex() {
        RLiveObjectService service = redisson.getLiveObjectService();
        CollectionEntity entity = new CollectionEntity();
        entity.id = "indexed";
        entity.tags = new ArrayList<>(List.of("old"));
        CollectionEntity attached = service.persist(entity);
        attached.getTags().add("new");
        assertThat(service.get(CollectionEntity.class, entity.id).getTags()).containsExactly("old", "new");
        assertThat(service.find(CollectionEntity.class, Conditions.eq("tags", "new"))).hasSize(1);
        attached.setTags(new ArrayList<>(List.of("other")));
        attached.getTags().add("updated");
        assertThat(service.get(CollectionEntity.class, entity.id).getTags()).containsExactly("other", "updated");
        assertThat(service.find(CollectionEntity.class, Conditions.eq("tags", "updated"))).hasSize(1);
        assertThat(service.find(CollectionEntity.class, Conditions.eq("tags", "new"))).isEmpty();
    }

    @Test
    public void testImplementationBasedWriteThrough() {
        RLiveObjectService service = redisson.getLiveObjectService();
        CollectionEntity entity = new CollectionEntity();
        entity.id = "existing";
        CollectionEntity attached = service.persist(entity);
        assertThat(attached.getCounts()).isInstanceOf(RMap.class).isEmpty();
        attached.getCounts().put("a", 1);
        assertThat(service.get(CollectionEntity.class, entity.id).getCounts()).containsEntry("a", 1);
        entity.counts = new HashMap<>(Map.of("b", 2));
        service.merge(entity);
        attached.getCounts().put("c", 3);
        assertThat(service.get(CollectionEntity.class, entity.id).getCounts()).containsExactlyInAnyOrderEntriesOf(Map.of("b", 2, "c", 3));
    }

    @Test
    public void testImplementationBasedImmutableLists() {
        for (org.redisson.client.codec.Codec codec : List.of(JsonJacksonCodec.INSTANCE, org.redisson.codec.JsonJackson3Codec.INSTANCE)) {
            RedissonClient client = Redisson.create(new org.redisson.config.Config(redisson.getConfig()).setCodec(codec));
            try {
                RLiveObjectService service = client.getLiveObjectService();
                CollectionEntity entity = new CollectionEntity();
                entity.id = codec.getClass().getSimpleName();
                entity.names = List.of("a");
                service.persist(entity);
                assertThat(service.get(CollectionEntity.class, entity.id).getNames()).containsExactly("a");
                entity.names = java.util.stream.Stream.of("b").toList();
                service.merge(entity);
                assertThat(service.get(CollectionEntity.class, entity.id).getNames()).containsExactly("b");
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    public void testNoTransformationOnAttach() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClassNoTransformation attached = service.attach(new TestClassNoTransformation("empty"));

        assertThat(attached.getCounts()).isNull();
        assertThat(service.get(TestClassNoTransformation.class, "empty")).isNull();
    }

    @Test
    public void testNoTransformationPreservesExplicitRedissonFields() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClassNoTransformation attached = service.attach(new TestClassNoTransformation("explicit"));

        assertThat(attached.getSharedCounts()).isNotNull();
        assertThat(attached.getEncodedCounts()).isInstanceOf(RMap.class);
        assertThat(attached.getOrders()).isInstanceOf(RList.class);
    }

    @Test
    public void testNoTransformationOnPersistAndMerge() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClassNoTransformation entity = new TestClassNoTransformation("counts");
        entity.setCounts(new HashMap<>());
        entity.getCounts().put("first", 1);
        service.persist(entity);

        TestClassNoTransformation loaded = service.get(TestClassNoTransformation.class, "counts");
        assertThat(loaded.getCounts()).isInstanceOf(HashMap.class).isEqualTo(entity.getCounts());

        entity.getCounts().put("second", 2);
        entity.setLabels(new ArrayList<>(Arrays.asList("a", "b")));
        service.merge(entity);
        loaded = service.get(TestClassNoTransformation.class, "counts");
        assertThat(loaded.getCounts()).isInstanceOf(HashMap.class).isEqualTo(entity.getCounts());
        assertThat(loaded.getLabels()).isInstanceOf(ArrayList.class).isEqualTo(entity.getLabels());
    }

    @Test
    public void testNoTransformation() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClassNoTransformation ts = new TestClassNoTransformation();
        ts = service.persist(ts);

        HashMap<String, String> m = new HashMap<>();
        ts.setContent(m);
        assertTrue(HashMap.class.isAssignableFrom(ts.getContent().getClass()));
        assertFalse(RMap.class.isAssignableFrom(ts.getContent().getClass()));

        HashSet<String> s = new HashSet<>();
        ts.setContent(s);
        assertTrue(HashSet.class.isAssignableFrom(ts.getContent().getClass()));
        assertFalse(RSet.class.isAssignableFrom(ts.getContent().getClass()));

        TreeSet<String> ss = new TreeSet<>();
        ts.setContent(ss);
        assertTrue(TreeSet.class.isAssignableFrom(ts.getContent().getClass()));
        assertFalse(RSortedSet.class.isAssignableFrom(ts.getContent().getClass()));

        ArrayList<String> al = new ArrayList<>();
        ts.setContent(al);
        assertTrue(ArrayList.class.isAssignableFrom(ts.getContent().getClass()));
        assertFalse(RList.class.isAssignableFrom(ts.getContent().getClass()));

        ConcurrentHashMap<String, String> chm = new ConcurrentHashMap<>();
        ts.setContent(chm);
        assertTrue(ConcurrentHashMap.class.isAssignableFrom(ts.getContent().getClass()));
        assertFalse(RMap.class.isAssignableFrom(ts.getContent().getClass()));

        ConcurrentLinkedQueue<String> clq = new ConcurrentLinkedQueue<>();
        ts.setContent(clq);
        assertTrue(ConcurrentLinkedQueue.class.isAssignableFrom(ts.getContent().getClass()));
        assertFalse(RQueue.class.isAssignableFrom(ts.getContent().getClass()));

        LinkedBlockingDeque<String> lbdq = new LinkedBlockingDeque<>();
        ts.setContent(lbdq);
        assertTrue(LinkedBlockingDeque.class.isAssignableFrom(ts.getContent().getClass()));
        assertFalse(RBlockingDeque.class.isAssignableFrom(ts.getContent().getClass()));

        LinkedList<String> ll = new LinkedList<>();
        ts.setContent(ll);
        assertTrue(LinkedList.class.isAssignableFrom(ts.getContent().getClass()));
        assertFalse(RDeque.class.isAssignableFrom(ts.getContent().getClass()));

    }

    @REntity
    public static class MyObject implements Serializable {

        @RId(generator = LongGenerator.class)
        private Long id;

        private Long myId;
        private String name;

        public MyObject() {
        }

        public MyObject(Long myId) {
            super();
            this.myId = myId;
        }

        public Long getMyId() {
            return myId;
        }

        public Long getId() {
            return id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

    }

    @Test
    public void test() {
        RLiveObjectService service = redisson.getLiveObjectService();

        MyObject object = new MyObject(20L);
        try {
            service.attach(object);
        } catch (Exception e) {
            assertEquals("Non-null value is required for the field with RId annotation.", e.getMessage());
        }
    }

    @Test
    public void testExpirable() {
        testWithParams(redisson -> {
            RLiveObjectService service = redisson.getLiveObjectService();
            TestIndexed myObject = new TestIndexed("123");
            myObject = service.persist(myObject);
            myObject.setName1("123345");
            myObject.setNum1(455);
            myObject.setColl(Arrays.asList(1L, 2L));
            assertThat(redisson.getKeys().count()).isEqualTo(6);
            assertTrue(service.asLiveObject(myObject).isExists());
            service.asRMap(myObject).expire(Duration.ofSeconds(1));
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
            assertThat(redisson.getKeys().count()).isZero();
        }, NOTIFY_KEYSPACE_EVENTS, "KEA");
    }

    @Test
    public void testMap() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClass myObject = new TestClass();
        myObject = service.persist(myObject);

        myObject.setValue("123345");
        assertEquals("123345", service.asRMap(myObject).get("value"));
        service.asRMap(myObject).put("value", "9999");
        assertEquals("9999", myObject.getValue());
    }
    
    @Test
    public void testRObject() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClass myObject = new TestClass();
        myObject = service.persist(myObject);
        try {
            ((RObject) myObject).isExists();
        } catch (Exception e) {
            assertEquals("Please use RLiveObjectService instance for this type of functions", e.getMessage());
        }
    }
    
    @REntity
    public static class SimpleObject {
        
        @RId(generator = UUIDGenerator.class)
        private String id;
        
        private Long value;
        
        public String getId() {
            return id;
        }
        
        public Long getValue() {
            return value;
        }
        
        public void setValue(Long value) {
            this.value = value;
        }
        
    }
    
    @REntity
    public static class ObjectWithList {
        
        @RId(generator = UUIDGenerator.class)
        private String id;
        
        private List<SimpleObject> objects;
        
        private SimpleObject so;
        
        public String getId() {
            return id;
        }
        
        public List<SimpleObject> getObjects() {
            return objects;
        }
        
        public void setSo(SimpleObject so) {
            this.so = so;
        }
        
        public SimpleObject getSo() {
            return so;
        }
        
    }

    @Test
    public void testStoreInnerObject() {
        RLiveObjectService service = redisson.getLiveObjectService();
        ObjectWithList so = new ObjectWithList();
        so = service.persist(so);

        SimpleObject s = new SimpleObject();
        s = service.persist(s);
        so.setSo(s);
        assertThat(s.getId()).isNotNull();
        so.getObjects().add(s);
        so = redisson.getLiveObjectService().detach(so);
        assertThat(so.getSo().getId()).isEqualTo(s.getId());
        assertThat(so.getObjects().get(0).getId()).isEqualTo(so.getSo().getId());
    }
    
    @Test
    public void testFieldWithoutIdSetter() {
        RLiveObjectService service = redisson.getLiveObjectService();
        SimpleObject so = new SimpleObject();
        so = service.persist(so);
        so.setValue(10L);

        so = redisson.getLiveObjectService().detach(so);
        assertThat(so.getId()).isNotNull();
        assertThat(so.getValue()).isEqualTo(10L);
        
        so = redisson.getLiveObjectService().get(SimpleObject.class, so.getId());
        assertThat(so.getId()).isNotNull();
        assertThat(so.getValue()).isEqualTo(10L);
    }
    
    @Test
    public void testCreateObjectsInRuntime() {
        RLiveObjectService service = redisson.getLiveObjectService();
        
        TestREntityWithMap so = new TestREntityWithMap();
        so = service.persist(so);
        
        so.getValue().put("1", "2");
        
        so = redisson.getLiveObjectService().detach(so);
        assertThat(so.getName()).isNotNull();
        assertThat(so.getValue()).containsKey("1");
        assertThat(so.getValue()).containsValue("2");
        
        so = redisson.getLiveObjectService().get(TestREntityWithMap.class, so.getName());
        assertThat(so.getName()).isNotNull();
        assertThat(so.getValue()).containsKey("1");
        assertThat(so.getValue()).containsValue("2");
    }
    
    @Test
    public void testFieldAccessor() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClass myObject = new TestClass();
        myObject = service.persist(myObject);

        myObject.setValue("123345");
        assertEquals("123345", myObject.get("value"));
        myObject.set("value", "9999");
        assertEquals("9999", myObject.get("value"));
        assertEquals("9999", myObject.getValue());
        try {
            myObject.get("555555");
        } catch (Exception e) {
            assertTrue(e instanceof NoSuchFieldException);
        }
        try {
            myObject.set("555555", "999");
        } catch (Exception e) {
            assertTrue(e instanceof NoSuchFieldException);
        }
    }

    @REntity
    public static class TestClassGetterSetter {

        @RId(generator = UUIDGenerator.class)
        private Serializable id;

        private String value;

        public Serializable getId() {
            return id;
        }

        public String getValue() {
            return value;
        }

        public void setValue(String value) {
            this.value = value;
        }

        @RGetter
        public <T> T readField(String field) {
            return null;
        }

        @RSetter
        public <T> void writeField(String field, T value) {
        }
    }

    @Test
    public void testFieldAccessorGetterSetter() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClassGetterSetter myObject = new TestClassGetterSetter();
        myObject = service.persist(myObject);

        myObject.setValue("123345");
        assertEquals("123345", myObject.readField("value"));
        myObject.writeField("value", "9999");
        assertEquals("9999", myObject.readField("value"));
        assertEquals("9999", myObject.getValue());
        try {
            myObject.readField("555555");
        } catch (Exception e) {
            assertTrue(e instanceof NoSuchFieldException);
        }
        try {
            myObject.writeField("555555", "999");
        } catch (Exception e) {
            assertTrue(e instanceof NoSuchFieldException);
        }
    }

    @REntity
    public static class TestClassConventionalAccessor {

        @RId(generator = UUIDGenerator.class)
        private Serializable id;

        private String value;

        public Serializable getId() {
            return id;
        }

        public String getValue() {
            return value;
        }

        public void setValue(String value) {
            this.value = value;
        }

        @RGetter
        public <T> T get(String field) {
            return null;
        }

        @RSetter
        public <T> void set(String field, T value) {
        }
    }

    @Test
    public void testGetterSetterAnnotationsOnConventionalNames() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClassConventionalAccessor myObject = new TestClassConventionalAccessor();
        myObject = service.persist(myObject);

        myObject.setValue("123345");
        assertEquals("123345", myObject.get("value"));
        myObject.set("value", "9999");
        assertEquals("9999", myObject.get("value"));
        assertEquals("9999", myObject.getValue());
        try {
            myObject.get("555555");
        } catch (Exception e) {
            assertTrue(e instanceof NoSuchFieldException);
        }
        try {
            myObject.set("555555", "999");
        } catch (Exception e) {
            assertTrue(e instanceof NoSuchFieldException);
        }
    }

    @REntity
    public static class TestClassReadOnlyAccessor {

        @RId(generator = UUIDGenerator.class)
        private Serializable id;

        private String value;

        public Serializable getId() {
            return id;
        }

        public String getValue() {
            return value;
        }

        public void setValue(String value) {
            this.value = value;
        }

        // Only a getter accessor is declared - a setter is not required.
        @RGetter
        public <T> T read(String field) {
            return null;
        }
    }

    @Test
    public void testReadOnlyGetterAccessor() {
        RLiveObjectService service = redisson.getLiveObjectService();
        TestClassReadOnlyAccessor myObject = new TestClassReadOnlyAccessor();
        myObject = service.persist(myObject);

        myObject.setValue("abc");
        assertEquals("abc", myObject.read("value"));
        myObject.setValue("xyz");
        assertEquals("xyz", myObject.read("value"));
        try {
            myObject.read("555555");
        } catch (Exception e) {
            assertTrue(e instanceof NoSuchFieldException);
        }
    }

    @Test
    public void testFieldAccessorPersistenceIntegration() {
        RLiveObjectService service = redisson.getLiveObjectService();
        DefaultNamingScheme scheme = new DefaultNamingScheme(redisson.getConfig().getCodec());

        TestClassGetterSetter object = new TestClassGetterSetter();
        object = service.persist(object);
        Serializable id = object.getId();

        // Write a field value through the @RSetter accessor.
        object.writeField("value", "persisted-value");

        // The value is written through to the backing Redis hash.
        assertEquals("persisted-value", service.asRMap(object).get("value"));
        assertTrue(redisson.getMap(scheme.getName(TestClassGetterSetter.class, id)).isExists());
        assertEquals("persisted-value",
                redisson.getMap(scheme.getName(TestClassGetterSetter.class, id)).get("value"));

        // Re-fetch a fresh live object by id and read it back via the @RGetter accessor.
        TestClassGetterSetter reloaded = service.get(TestClassGetterSetter.class, id);
        assertEquals("persisted-value", reloaded.readField("value"));
        assertEquals("persisted-value", reloaded.getValue());

        // Writing through the @RSetter accessor on the reloaded instance also persists.
        reloaded.writeField("value", "updated-value");
        assertEquals("updated-value",
                redisson.getMap(scheme.getName(TestClassGetterSetter.class, id)).get("value"));
        assertEquals("updated-value", object.readField("value"));
    }

    @Test
    public void testCollectionRewrite() {
        Customer c = new Customer("123");
        c = redisson.getLiveObjectService().merge(c);
        
        Order o1 = new Order(c);
        o1 = redisson.getLiveObjectService().merge(o1);
        assertThat(o1.getId()).isEqualTo(1);
        c.getOrders().add(o1);
        
        Order o2 = new Order(c);
        o2 = redisson.getLiveObjectService().merge(o2);
        assertThat(o2.getId()).isEqualTo(2);
        c.getOrders().add(o2);
        
        assertThat(c.getOrders().size()).isEqualTo(2);

        assertThat(redisson.getKeys().count()).isEqualTo(7);
        
        List<Order> list = new ArrayList<>();
        Order o3 = new Order(c);
        o3 = redisson.getLiveObjectService().merge(o3);
        assertThat(o3.getId()).isEqualTo(3);
        list.add(o3);
        c.setOrders(list);
        
        assertThat(c.getOrders().size()).isEqualTo(1);
    }
    
    @REntity
    public static class Customer {
        
        @RId
        private String id;
        
        @RCascade(RCascadeType.ALL)
        private List<Order> orders = new ArrayList<>();
        
        public Customer() {
        }
        
        public Customer(String id) {
            super();
            this.id = id;
        }

        public void addOrder(Order order) {
            getOrders().add(order);
        }

        public void setOrders(List<Order> orders) {
            this.orders = orders;
        }
        
        public List<Order> getOrders() {
            return orders;
        }
        
        public String getId() {
            return id;
        }
        
    }
    
    @REntity
    public static class Order {
        
        @RId(generator = LongGenerator.class)
        private Long id;
        
        @RCascade({RCascadeType.PERSIST, RCascadeType.DETACH})
        private Customer customer;
        
        public Order() {
        }
        
        public Order(Customer customer) {
            super();
            this.customer = customer;
        }

        public void setCustomer(Customer customer) {
            this.customer = customer;
        }
        
        public Customer getCustomer() {
            return customer;
        }
        
        public Long getId() {
            return id;
        }
        
    }
    
    @REntity
    public static class SetterEncapsulation {
        
        @RId(generator = LongGenerator.class)
        private Long id;

        @RObjectField(codec = JsonJacksonCodec.class)
        private Map<String, Integer> map;
        
        public SetterEncapsulation() {
        }
        
        public Long getId() {
            return id;
        }
        
        public Integer getItem(String name) {
            return getMap().get(name);
        }
        
        public void addItem(String name, Integer amount) {
            getMap().put(name, amount);
        }
        
        protected Map<String, Integer> getMap() {
            return map;
        }
        
    }

    @Test
    public void testSetterEncapsulation() {
        SetterEncapsulation se = new SetterEncapsulation();
        se = redisson.getLiveObjectService().persist(se);
        
        assertThat(redisson.getKeys().count()).isEqualTo(2);
        
        se.addItem("1", 1);
        se.addItem("2", 2);
        
        assertThat(redisson.getKeys().count()).isEqualTo(3);
        
        se = redisson.getLiveObjectService().get(SetterEncapsulation.class, se.getId());
        
        assertThat(se.getItem("1")).isEqualTo(1);
        assertThat(se.getItem("2")).isEqualTo(2);
    }

    @Test
    public void testObjectShouldNotBeAttached() {
        Assertions.assertThrows(IllegalArgumentException.class, () -> {
            Customer customer = new Customer("12");
            customer = redisson.getLiveObjectService().persist(customer);
            Order order = new Order();
            customer.getOrders().add(order);
        });
    }
    
    @Test
    public void testObjectShouldNotBeAttached2() {
        Customer customer = new Customer("12");
        Order order = new Order(customer);
        order = redisson.getLiveObjectService().persist(order);
    }

    @Test
    public void testDeleteList() {
        Customer customer = new Customer("12");
        Order order = new Order(customer);
        customer.getOrders().add(order);
        Order order2 = new Order(customer);
        customer.getOrders().add(order2);

        order = redisson.getLiveObjectService().persist(order);
        assertThat(redisson.getKeys().count()).isEqualTo(5);
        
        redisson.getLiveObjectService().delete(order.getCustomer());
        assertThat(redisson.getKeys().count()).isEqualTo(1);
    }

    @Test
    public void testDeleteNotExisted() {
        RLiveObjectService service = redisson.getLiveObjectService();
        assertThat(service.delete(Customer.class, "id")).isZero();
    }

    @Test
    public void testDeleteMultipleIds() {
        Customer customer1 = new Customer("1");
        Customer customer2 = new Customer("2");
        RLiveObjectService ls = redisson.getLiveObjectService();
        ls.persist(customer1, customer2);
        assertThat(ls.delete(Customer.class, "1", "2")).isEqualTo(2);
        assertThat(redisson.getKeys().count()).isZero();
    }


    @Test
    public void testDelete() {
        Customer customer = new Customer("12");
        Order order = new Order(customer);
        order = redisson.getLiveObjectService().persist(order);
        assertThat(redisson.getKeys().count()).isEqualTo(3);
        
        Customer persistedCustomer = order.getCustomer();
        redisson.getLiveObjectService().delete(order);
        assertThat(redisson.getKeys().count()).isEqualTo(2);
        
        redisson.getLiveObjectService().delete(persistedCustomer);
        assertThat(redisson.getKeys().count()).isEqualTo(1);
    }
    
    @Test
    public void testObjectShouldBeAttached() {
        Customer customer = new Customer("12");
        customer = redisson.getLiveObjectService().persist(customer);
        Order order = new Order();
        order = redisson.getLiveObjectService().persist(order);
        customer.getOrders().add(order);
        
        customer = redisson.getLiveObjectService().detach(customer);
        assertThat(customer.getClass()).isSameAs(Customer.class);
        assertThat(customer.getId()).isNotNull();
        List<Order> orders = customer.getOrders();
        assertThat(orders.get(0)).isNotNull();

        customer = redisson.getLiveObjectService().get(Customer.class, customer.getId());
        assertThat(customer.getId()).isNotNull();
        assertThat(customer.getOrders().get(0)).isNotNull();
    }

    @Test
    public void testCyclicRefsDuringDetach() {
        Customer customer = new Customer("12");
        customer = redisson.getLiveObjectService().persist(customer);
        Order order = new Order();
        order = redisson.getLiveObjectService().persist(order);
        order.setCustomer(customer);
        customer.getOrders().add(order);
        
        customer = redisson.getLiveObjectService().detach(customer);

        assertThat(customer.getClass()).isSameAs(Customer.class);
        assertThat(customer.getId()).isNotNull();
        List<Order> orders = customer.getOrders();
        assertThat(orders.get(0).getCustomer()).isSameAs(customer);
        
        customer = redisson.getLiveObjectService().get(Customer.class, customer.getId());
        
        assertThat(customer.getId()).isNotNull();
        Order o = customer.getOrders().get(0);
        assertThat(o.getCustomer().getId()).isEqualTo(customer.getId());
    }

    @REntity
    public static class ClassWithoutIdSetterGetter {
        
        @RId(generator = LongGenerator.class)
        private Long id;
        
        private String name;

        protected ClassWithoutIdSetterGetter() {
        }
        
        public ClassWithoutIdSetterGetter(String name) {
            super();
            this.name = name;
        }
        
        public String getName() {
            return name;
        }
        
    }

    @Test
    public void testWithoutIdSetterGetter() {
        ClassWithoutIdSetterGetter sg = new ClassWithoutIdSetterGetter();
        sg = redisson.getLiveObjectService().persist(sg);
    }

    @Test
    public void testProtectedConstructor() {
        ClassWithoutIdSetterGetter sg = new ClassWithoutIdSetterGetter("1234");
        sg = redisson.getLiveObjectService().persist(sg);
        assertThat(sg.getName()).isEqualTo("1234");
    }

    @REntity
    public static class Animal {

        @RId(generator = LongGenerator.class)
        private Long id;

        private String name;

        protected Animal() {
        }

        public Animal(String name) {
            super();
            this.name = name;
        }

        public String getName() {
            return name;
        }

    }

    public static class Dog extends Animal {
        private String breed;

        public Dog(String name) {
            super(name);
        }

        protected Dog() {
        }

        public void setBreed(String breed) {
            this.breed = breed;
        }

        public String getBreed() {
            return breed;
        }
    }

    @Test
    public void testEnum() {
        RLiveObjectService liveObjectService = redisson.getLiveObjectService();
        liveObjectService.registerClass(TestEnum.class);

        String id = "1";
        TestEnum entry = new TestEnum();
        entry.setId(id);
        entry.setMyEnum1(TestEnum.MyEnum.A);
        entry = liveObjectService.persist(entry);

        TestEnum liveEntry = liveObjectService.get(TestEnum.class, id);
        assertThat(liveEntry.getMyEnum1()).isEqualTo(TestEnum.MyEnum.A);
        assertThat(liveEntry.getMyEnum2()).isNull();
        
        entry.setMyEnum2(TestEnum.MyEnum.B);
        assertThat(liveEntry.getMyEnum2()).isEqualTo(TestEnum.MyEnum.B);
    }
    
    @Test
    public void testInheritedREntity() {
        Dog d = new Dog("Fido");
        d.setBreed("lab");

        d = redisson.getLiveObjectService().persist(d);

        assertThat(d.getName()).isEqualTo("Fido");
        assertThat(d.getBreed()).isEqualTo("lab");
    }

    @Test
    public void testMapOfInheritedEntity() {
        RMap<String, Dog> dogs = redisson.getMap("dogs");
        Dog d = new Dog("Fido");
        d = redisson.getLiveObjectService().persist(d);
        d.setBreed("lab");
        dogs.put("key", d);
        dogs = redisson.getMap("dogs");
        assertThat(dogs.size()).isEqualTo(1);
        assertThat(dogs.get("key").getBreed()).isEqualTo("lab");
    }

    public static class MyCustomer extends Customer {

        @RCascade(RCascadeType.ALL)
        private List<Order> specialOrders = new ArrayList<>();

        public MyCustomer() {
        }

        public MyCustomer(String id) {
            super(id);
        }

        public void addSpecialOrder(Order order) {
            getSpecialOrders().add(order);
        }

        public void setSpecialOrders(List<Order> orders) {
            this.specialOrders = orders;
        }

        public List<Order> getSpecialOrders() {
            return specialOrders;
        }
    }
    
    @Test
    public void testCyclicRefsWithInheritedREntity() {
        MyCustomer customer = new MyCustomer("12");
        customer = redisson.getLiveObjectService().persist(customer);
        Order order = new Order();
        order = redisson.getLiveObjectService().persist(order);
        order.setCustomer(customer);
        customer.getOrders().add(order);
        Order special = new Order();
        special = redisson.getLiveObjectService().persist(special);
        order.setCustomer(customer);
        customer.addSpecialOrder(special);

        customer = redisson.getLiveObjectService().detach(customer);
        assertThat(customer.getClass()).isSameAs(MyCustomer.class);
        assertThat(customer.getId()).isNotNull();
        List<Order> orders = customer.getOrders();
        assertThat(orders.get(0)).isNotNull();
        List<Order> specials = customer.getSpecialOrders();
        assertThat(specials.get(0)).isNotNull();

        customer = redisson.getLiveObjectService().get(MyCustomer.class, customer.getId());
        assertThat(customer.getId()).isNotNull();
        assertThat(customer.getOrders().get(0)).isNotNull();
        assertThat(customer.getSpecialOrders().get(0)).isNotNull();
    }

    public static class MyObjectWithList extends ObjectWithList {
        protected MyObjectWithList() {
            super();
        }

        private String name;

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    @Test
    public void testStoreInnerObjectWithInheritedREntity() {
        RLiveObjectService service = redisson.getLiveObjectService();
        MyObjectWithList so = new MyObjectWithList();
        so = service.persist(so);

        SimpleObject s = new SimpleObject();
        s = service.persist(s);

        so.setSo(s);
        assertThat(s.getId()).isNotNull();
        so.getObjects().add(s);
        so.setName("name");

        so = redisson.getLiveObjectService().detach(so);
        assertThat(so.getSo().getId()).isEqualTo(s.getId());
        assertThat(so.getObjects().get(0).getId()).isEqualTo(so.getSo().getId());
        assertThat(so.getName()).isEqualTo("name");
    }

    @REntity
    public static class HasIsAccessor {
        @RId(generator = LongGenerator.class)
        private Long id;

        boolean good;

        public boolean isGood() {
            return good;
        }

        public void setGood(boolean good) {
            this.good = good;
        }
    }

    @Test
    @Timeout(10)
    public void testBatchedMerge() {
        RLiveObjectService s = redisson.getLiveObjectService();

        List<TestREntity> objects = new ArrayList<>();
        int objectsAmount = 100000;
        for (int i = 0; i < objectsAmount; i++) {
            TestREntity e = new TestREntity();
            e.setName("" + i);
            e.setValue("value" + i);
            objects.add(e);
        }
        List<Object> attachedObjects = s.merge(objects.toArray());
        assertThat(attachedObjects).hasSize(objectsAmount);

        objects.clear();
        for (int i = 0; i < objectsAmount; i++) {
            TestREntity e = new TestREntity();
            e.setName("" + i);
            e.setValue("value" + i*1000);
            objects.add(e);
        }
        List<Object> attachedObjects2 = s.merge(objects.toArray());
        assertThat(attachedObjects2).hasSize(objectsAmount);

        TestREntity e = (TestREntity) attachedObjects2.get(1);
        assertThat(e.getName()).isNotNull();
        assertThat(e.getValue()).isEqualTo("value1000");

        assertThat(redisson.getKeys().count()).isEqualTo(objectsAmount);
    }

    @Test
    @Timeout(40)
    public void testBatchedPersist() {
        RLiveObjectService s = redisson.getLiveObjectService();

        List<TestREntity> objects = new ArrayList<>();
        int objectsAmount = 600000;
        for (int i = 0; i < objectsAmount; i++) {
            TestREntity e = new TestREntity();
            e.setName("" + i);
            e.setValue("value" + i);
            objects.add(e);
        }
        List<Object> attachedObjects = s.persist(objects.toArray());
        assertThat(attachedObjects).hasSize(objectsAmount);

        TestREntity e = (TestREntity) attachedObjects.get(0);
        assertThat(e.getName()).isNotNull();
        e.setValue("test");
        assertThat(e.getValue()).isEqualTo("test");

        TestREntity rr = s.get(TestREntity.class, "0");
        assertThat(rr.getValue()).isEqualTo("test");

        assertThat(redisson.getKeys().count()).isEqualTo(objectsAmount);
    }

    @Test
    public void testIsAccessor() {
        HasIsAccessor o = new HasIsAccessor();
        o.setGood(true);
        o = redisson.getLiveObjectService().persist(o);
        assertThat(o.isGood()).isEqualTo(true);
    }

}
