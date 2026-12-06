package org.hongxi.jaws.common.util;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression check: {@link ReflectUtils} method-descriptor building and the
 * class-name <-> {@link Class} conversion, including primitives and multi-dim
 * arrays, plus the cached round-trip between {@code forName} and {@code getName}.
 */
class ReflectUtilsTest {

    @SuppressWarnings("unused")
    static class Sample {
        public void noParam() {
        }

        public void primitives(int a, boolean b) {
        }

        public void objects(String s, List<?> l) {
        }

        public void arrays(int[] a, String[][] b) {
        }
    }

    @Test
    void emptyParamMethodDescIsVoid() throws Exception {
        assertEquals("void", ReflectUtils.getMethodParamDesc(Sample.class.getMethod("noParam")));
    }

    @Test
    void paramDescJoinsPrimitiveNames() throws Exception {
        assertEquals("int,boolean",
                ReflectUtils.getMethodParamDesc(Sample.class.getMethod("primitives", int.class, boolean.class)));
    }

    @Test
    void paramDescJoinsFullyQualifiedObjectNames() throws Exception {
        assertEquals("java.lang.String,java.util.List",
                ReflectUtils.getMethodParamDesc(Sample.class.getMethod("objects", String.class, List.class)));
    }

    @Test
    void paramDescRendersArraySuffix() throws Exception {
        assertEquals("int[],java.lang.String[][]",
                ReflectUtils.getMethodParamDesc(
                        Sample.class.getMethod("arrays", int[].class, String[][].class)));
    }

    @Test
    void methodDescWrapsParamDescInParentheses() {
        assertEquals("op()", ReflectUtils.getMethodDesc("op", null));
        assertEquals("op(int)", ReflectUtils.getMethodDesc("op", "int"));
    }

    @Test
    void methodDescCombinesNameAndParam() throws Exception {
        // name + "(" + paramDesc + ")"
        assertEquals("primitives(int,boolean)",
                ReflectUtils.getMethodDesc(Sample.class.getMethod("primitives", int.class, boolean.class)));
        assertEquals("noParam(void)", ReflectUtils.getMethodDesc(Sample.class.getMethod("noParam")));
    }

    @Test
    void forNameResolvesPrimitiveAndObject() throws Exception {
        assertEquals(int.class, ReflectUtils.forName("int"));
        assertEquals(boolean.class, ReflectUtils.forName("boolean"));
        assertEquals(String.class, ReflectUtils.forName("java.lang.String"));
    }

    @Test
    void forNameResolvesArrays() throws Exception {
        assertEquals(int[].class, ReflectUtils.forName("int[]"));
        assertEquals(String[][].class, ReflectUtils.forName("java.lang.String[][]"));
    }

    @Test
    void forNameReturnsNullForBlank() throws Exception {
        assertNull(ReflectUtils.forName(null));
        assertNull(ReflectUtils.forName(""));
    }

    @Test
    void forNamesHandlesEmptyAndVoidAsNoArgs() throws Exception {
        assertEquals(0, ReflectUtils.forNames(null).length);
        assertEquals(0, ReflectUtils.forNames("").length);
        assertEquals(0, ReflectUtils.forNames("void").length);
    }

    @Test
    void forNamesSplitsCommaSeparatedList() throws Exception {
        Class<?>[] types = ReflectUtils.forNames("int,java.lang.String");

        assertArrayEquals(new Class<?>[]{int.class, String.class}, types);
    }

    @Test
    void getNameHandlesNullAndPrimitives() {
        assertNull(ReflectUtils.getName(null));
        assertEquals("int", ReflectUtils.getName(int.class));
        assertEquals("java.lang.String", ReflectUtils.getName(String.class));
        assertEquals("int[]", ReflectUtils.getName(int[].class));
    }

    @Test
    void forNameAndNameRoundTrip() throws Exception {
        assertEquals("java.lang.String[][]", ReflectUtils.getName(ReflectUtils.forName("java.lang.String[][]")));
        assertEquals("int", ReflectUtils.getName(ReflectUtils.forName("int")));
    }

    @Test
    void getPrimitiveClassMapsKnownNames() {
        assertEquals(boolean.class, ReflectUtils.getPrimitiveClass("boolean"));
        assertEquals(int.class, ReflectUtils.getPrimitiveClass("int"));
        assertEquals(Void.TYPE, ReflectUtils.getPrimitiveClass("void"));
    }

    @Test
    void getPrimitiveClassReturnsNullForNonPrimitive() {
        assertNull(ReflectUtils.getPrimitiveClass("foo"));
        assertNull(ReflectUtils.getPrimitiveClass("java.lang.String"));
    }
}
