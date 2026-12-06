package org.hongxi.jaws.common.util;

import org.hongxi.jaws.rpc.DefaultRequest;
import org.hongxi.jaws.rpc.DefaultResponse;
import org.hongxi.jaws.rpc.URL;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression check: {@link RpcUtils} service-key / protocol-key composition,
 * group & version resolution from request attachments (falling back to framework
 * defaults), and error-response construction.
 */
class RpcUtilsTest {

    @Test
    void serviceKeyJoinsGroupInterfaceVersion() {
        assertEquals("grp/com.Foo/2.0", RpcUtils.getServiceKey("grp", "com.Foo", "2.0"));
    }

    @Test
    void urlServiceKeyUsesFrameworkDefaultsWhenUnset() {
        URL url = new URL("jaws", "10.0.0.1", 20880, "com.Foo");

        // group default "default_rpc", version default "1.0"
        assertEquals("default_rpc/com.Foo/1.0", RpcUtils.getServiceKey(url));
    }

    @Test
    void requestServiceKeyReadsGroupAndVersionAttachments() {
        DefaultRequest request = new DefaultRequest();
        request.setInterfaceName("com.Foo");
        request.setAttachment("group", "gray");
        request.setAttachment("version", "3.1");

        assertEquals("gray/com.Foo/3.1", RpcUtils.getServiceKey(request));
    }

    @Test
    void groupAndVersionFallBackToDefaultsWhenAbsent() {
        DefaultRequest request = new DefaultRequest();

        assertEquals("default_rpc", RpcUtils.getGroupFromRequest(request));
        assertEquals("1.0", RpcUtils.getVersionFromRequest(request));
    }

    @Test
    void getValueFromRequestPrefersAttachmentOverDefault() {
        DefaultRequest request = new DefaultRequest();
        request.setAttachment("k", "v");

        assertEquals("v", RpcUtils.getValueFromRequest(request, "k", "fallback"));
        assertEquals("fallback", RpcUtils.getValueFromRequest(request, "missing", "fallback"));
    }

    @Test
    void buildErrorResponseCarriesRequestIdAndThrowable() {
        RuntimeException boom = new RuntimeException("boom");

        DefaultResponse byId = RpcUtils.buildErrorResponse(42L, boom);
        DefaultRequest request = new DefaultRequest();
        request.setRequestId(7L);
        DefaultResponse byRequest = RpcUtils.buildErrorResponse(request, boom);

        assertEquals(42L, byId.getRequestId());
        assertSame(boom, byId.getThrowable());
        assertEquals(7L, byRequest.getRequestId());
        assertSame(boom, byRequest.getThrowable());
    }

    @Test
    void protocolKeyComposesEndpointAndIdentity() {
        URL url = new URL("jaws", "10.0.0.1", 20880, "com.Foo");

        assertEquals("jaws://10.0.0.1:20880/default_rpc/com.Foo/1.0",
                RpcUtils.getProtocolKey(url));
    }

    @Test
    void requestToStringSummarizesCallDescriptor() {
        DefaultRequest request = new DefaultRequest();
        request.setRequestId(9L);
        request.setInterfaceName("com.Foo");
        request.setMethodName("bar");
        request.setParamDesc("Ljava/lang/String;");

        String text = RpcUtils.toString(request);

        assertTrue(text.contains("requestId=9"));
        assertTrue(text.contains("interface=com.Foo"));
        assertTrue(text.contains("method=bar(Ljava/lang/String;)"));
    }

    @Test
    void nullAttachmentsMapYieldsDefaults() {
        DefaultRequest request = new DefaultRequest();
        Map<String, String> nullAttachments = null;
        request.setAttachments(nullAttachments);

        // getAttachments() returns empty map, so default is used
        assertEquals("default", RpcUtils.getValueFromRequest(request, "any", "default"));
    }
}
