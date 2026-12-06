package org.hongxi.jaws.common.util;

import org.hongxi.jaws.exception.JawsBizException;
import org.junit.jupiter.api.Test;

import java.io.Serial;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression check: {@link ExceptionUtils} classification, provider-to-consumer
 * exception conversion (pass-through vs. stack-trace wrapping) and the server-side
 * stack masking helper.
 */
class ExceptionUtilsTest {

    /** Checked exception declared on {@link DeclaringService#op()}. */
    static class CustomException extends Exception {
        @Serial
        private static final long serialVersionUID = 1L;
    }

    /** A non-JDK, non-framework runtime exception used to exercise the wrapping path. */
    static class ForeignException extends RuntimeException {
        @Serial
        private static final long serialVersionUID = 1L;

        ForeignException(String message) {
            super(message);
        }
    }

    interface DeclaringService {
        void op() throws CustomException;
    }

    interface PlainService {
        void op();
    }

    @Test
    void isBizExceptionOnlyMatchesBizType() {
        assertTrue(ExceptionUtils.isBizException(new JawsBizException("biz")));
        assertFalse(ExceptionUtils.isBizException(new RuntimeException("plain")));
    }

    @Test
    void setMockStackTraceReplacesFramesAndIsNullSafe() {
        RuntimeException e = new RuntimeException("boom");
        assertTrue(e.getStackTrace().length > 1);

        ExceptionUtils.setMockStackTrace(e);

        assertArrayEquals(ExceptionUtils.REMOTE_MOCK_STACK, e.getStackTrace());
        // must not throw on null
        ExceptionUtils.setMockStackTrace(null);
    }

    @Test
    void declaredCheckedExceptionPassesThrough() throws Exception {
        CustomException e = new CustomException();
        Method m = DeclaringService.class.getMethod("op");

        assertSame(e, ExceptionUtils.toSerializableException(e, m, null));
    }

    @Test
    void jdkExceptionPassesThrough() {
        IllegalArgumentException e = new IllegalArgumentException("x");

        assertSame(e, ExceptionUtils.toSerializableException(e, null, null));
    }

    @Test
    void jawsExceptionPassesThrough() {
        JawsBizException e = new JawsBizException("biz");

        assertSame(e, ExceptionUtils.toSerializableException(e, null, null));
    }

    @Test
    void exceptionWithSameClassLoaderAsInterfacePassesThrough() throws Exception {
        ForeignException e = new ForeignException("foreign");
        Method m = PlainService.class.getMethod("op");

        // not declared by method, not JDK/framework, but shares the interface classloader
        assertSame(e, ExceptionUtils.toSerializableException(e, m, PlainService.class));
    }

    @Test
    void foreignExceptionIsWrappedWithRenderedStack() {
        ForeignException e = new ForeignException("foreign");

        Exception result = ExceptionUtils.toSerializableException(e, null, null);

        assertInstanceOf(RuntimeException.class, result);
        assertNotSame(e, result);
        assertTrue(result.getMessage().contains(ForeignException.class.getName()));
        assertTrue(result.getMessage().contains("foreign"));
    }

    @Test
    void toStringRendersClassNameMessageAndFrames() {
        ForeignException e = new ForeignException("detail");

        String text = ExceptionUtils.toString(e);

        assertTrue(text.startsWith(ForeignException.class.getName() + ": detail"));
        assertTrue(text.contains("\tat "));
    }

    @Test
    void toStringOmitsSeparatorWhenMessageIsNull() {
        ForeignException e = new ForeignException(null);

        String text = ExceptionUtils.toString(e);

        assertTrue(text.startsWith(ForeignException.class.getName()));
        assertFalse(text.contains(": null"));
    }
}
