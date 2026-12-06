package org.hongxi.jaws.common.util;

import org.hongxi.jaws.rpc.URL;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression check: {@link UrlUtils} must split multi-registry address strings,
 * fold comma-separated backup nodes into the {@code backup} parameter, and fill
 * default protocol / port / path / parameters only where the address omitted them.
 */
class UrlUtilsTest {

    @Test
    void blankAddressYieldsNoRegistries() {
        assertNull(UrlUtils.parseURLs(null, null));
        assertNull(UrlUtils.parseURLs("", null));
    }

    @Test
    void fullAddressIsParsedVerbatim() {
        List<URL> urls = UrlUtils.parseURLs("jaws://10.0.0.1:20880/svc", null);

        assertEquals(1, urls.size());
        URL url = urls.get(0);
        assertEquals("jaws", url.getProtocol());
        assertEquals("10.0.0.1", url.getHost());
        assertEquals(20880, url.getPort());
        assertEquals("svc", url.getPath());
    }

    @Test
    void missingProtocolFallsBackToDefaultJaws() {
        URL url = UrlUtils.parseURLs("10.0.0.1:20880/svc", null).get(0);

        assertEquals("jaws", url.getProtocol());
        assertEquals("10.0.0.1", url.getHost());
        assertEquals(20880, url.getPort());
    }

    @Test
    void missingPortIsFilledFromDefaults() {
        Map<String, String> defaults = new HashMap<>();
        defaults.put("port", "8848");

        URL url = UrlUtils.parseURLs("jaws://10.0.0.1/svc", defaults).get(0);

        assertEquals(8848, url.getPort());
    }

    @Test
    void invalidDefaultPortIsTreatedAsZero() {
        Map<String, String> defaults = new HashMap<>();
        defaults.put("port", "not-a-number");

        URL url = UrlUtils.parseURLs("10.0.0.1/svc", defaults).get(0);

        assertEquals(0, url.getPort());
    }

    @Test
    void missingPathIsFilledFromDefaults() {
        Map<String, String> defaults = new HashMap<>();
        defaults.put("path", "org.hongxi.jaws.Default");

        URL url = UrlUtils.parseURLs("jaws://10.0.0.1:20880", defaults).get(0);

        assertEquals("org.hongxi.jaws.Default", url.getPath());
    }

    @Test
    void commaSeparatedNodesAreFoldedIntoBackupParameter() {
        URL url = UrlUtils
                .parseURLs("jaws://10.0.0.1:20880/svc,10.0.0.2:20880,10.0.0.3:20880", null)
                .get(0);

        assertEquals("10.0.0.2:20880,10.0.0.3:20880", url.getParameter(URL.BACKUP_KEY));
        assertEquals(3, url.getBackupUrls().size());
    }

    @Test
    void multipleRegistriesAreSplitOnPipeAndSemicolon() {
        List<URL> pipe = UrlUtils.parseURLs(
                "jaws://10.0.0.1:20880/svc|jaws://10.0.0.2:20880/svc", null);
        List<URL> semi = UrlUtils.parseURLs(
                "jaws://10.0.0.1:20880/svc;jaws://10.0.0.2:20880/svc", null);

        assertEquals(2, pipe.size());
        assertEquals(2, semi.size());
        assertEquals("10.0.0.2", semi.get(1).getHost());
    }

    @Test
    void defaultParametersFillOnlyMissingKeys() {
        Map<String, String> defaults = new HashMap<>();
        defaults.put("timeout", "999");
        defaults.put("retries", "2");

        URL url = UrlUtils.parseURLs("jaws://10.0.0.1:20880/svc?timeout=100", defaults).get(0);

        // already present on the address -> not overwritten
        assertEquals("100", url.getParameter("timeout"));
        // absent on the address -> filled from defaults
        assertEquals("2", url.getParameter("retries"));
    }

    @Test
    void reservedDefaultKeysAreNotMergedAsParameters() {
        Map<String, String> defaults = new HashMap<>();
        defaults.put("protocol", "jaws");
        defaults.put("port", "20880");
        defaults.put("path", "svc");
        defaults.put("host", "ignored");

        URL url = UrlUtils.parseURLs("1.2.3.4", defaults).get(0);

        assertNull(url.getParameter("host"));
        assertNull(url.getParameter("path"));
        assertEquals("jaws", url.getProtocol());
        assertEquals(20880, url.getPort());
    }
}
