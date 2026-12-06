package org.hongxi.jaws.common.util;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression check: {@link GenericUtils} generic-invocation parameter/argument
 * conversion (primitive widening, Map<->POJO, collection->array) and result
 * shaping via {@code toGenericResult}.
 */
class GenericUtilsTest {

    public static class Pojo {
        private String name;
        private int age;
        private boolean active;

        public Pojo() {
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public int getAge() {
            return age;
        }

        public void setAge(int age) {
            this.age = age;
        }

        public boolean isActive() {
            return active;
        }

        public void setActive(boolean active) {
            this.active = active;
        }
    }

    /** No setter for {@code tag}; exercises direct field assignment. */
    public static class FieldPojo {
        public String tag;
    }

    /** No no-arg constructor; conversion falls back to returning the map. */
    public static class NoCtorPojo {
        NoCtorPojo(String ignored) {
        }
    }

    @Test
    void buildParameterDescJoinsWithComma() {
        assertEquals("", GenericUtils.buildParameterDesc(null));
        assertEquals("", GenericUtils.buildParameterDesc(new String[]{}));
        assertEquals("int", GenericUtils.buildParameterDesc(new String[]{"int"}));
        assertEquals("int,java.lang.String",
                GenericUtils.buildParameterDesc(new String[]{"int", "java.lang.String"}));
    }

    @Test
    void convertArgumentPassesNullAndExactType() {
        assertNull(GenericUtils.convertArgument(null, String.class));
        String s = "value";
        assertSame(s, GenericUtils.convertArgument(s, String.class));
    }

    @Test
    void convertArgumentToStringUsesToString() {
        assertEquals("123", GenericUtils.convertArgument(123, String.class));
    }

    @Test
    void convertArgumentNarrowsNumbers() {
        assertEquals(3, GenericUtils.convertArgument(3.9d, int.class));
        assertEquals(5L, GenericUtils.convertArgument(5, long.class));
        assertEquals((byte) 7, GenericUtils.convertArgument(7, byte.class));
        assertEquals((short) 9, GenericUtils.convertArgument(9, short.class));
    }

    @Test
    void convertArgumentHandlesBooleanAndChar() {
        assertEquals(Boolean.TRUE, GenericUtils.convertArgument("true", boolean.class));
        assertEquals('a', GenericUtils.convertArgument("ab", char.class));
        assertEquals('\0', GenericUtils.convertArgument("", char.class));
    }

    @Test
    void convertArgumentCollectionToArray() {
        Object result = GenericUtils.convertArgument(Arrays.asList(1, 2, 3), int[].class);

        assertInstanceOf(int[].class, result);
        assertArrayEquals(new int[]{1, 2, 3}, (int[]) result);
    }

    @Test
    void convertMapToPojoUsesSetters() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("name", "hongxi");
        map.put("age", 30);
        map.put("active", true);

        Pojo pojo = GenericUtils.convertMapToPojo(map, Pojo.class);

        assertEquals("hongxi", pojo.getName());
        assertEquals(30, pojo.getAge());
        assertTrue(pojo.isActive());
    }

    @Test
    void convertMapToPojoFallsBackToFieldAccess() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("tag", "field-value");

        FieldPojo pojo = GenericUtils.convertMapToPojo(map, FieldPojo.class);

        assertEquals("field-value", pojo.tag);
    }

    @Test
    void convertMapToPojoReturnsMapWhenNoDefaultCtor() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("a", "b");

        assertSame(map, GenericUtils.convertMapToPojo(map, NoCtorPojo.class));
    }

    @Test
    void toGenericResultPassesThroughSimpleTypesAndContainers() {
        assertNull(GenericUtils.toGenericResult(null));
        assertEquals("str", GenericUtils.toGenericResult("str"));
        assertEquals(42, GenericUtils.toGenericResult(42));
        List<Integer> list = List.of(1, 2);
        assertSame(list, GenericUtils.toGenericResult(list));
        int[] arr = {1, 2};
        assertSame(arr, GenericUtils.toGenericResult(arr));
    }

    @Test
    void toGenericResultConvertsPojoToMap() {
        Pojo pojo = new Pojo();
        pojo.setName("n");
        pojo.setAge(18);
        pojo.setActive(false);

        Object result = GenericUtils.toGenericResult(pojo);

        assertInstanceOf(Map.class, result);
        Map<?, ?> map = (Map<?, ?>) result;
        assertEquals("n", map.get("name"));
        assertEquals(18, map.get("age"));
        assertEquals(false, map.get("active"));
    }
}
