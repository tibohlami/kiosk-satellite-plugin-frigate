package io.github.tibohlami.ksplugins.frigate.api;

import io.github.tibohlami.ksplugins.frigate.model.BirdseyeInfo;
import org.junit.Test;

import static org.junit.Assert.*;

public class BirdseyeConfigParserTest {

    @Test
    public void testParseEnabledWithoutRestream() throws Exception {
        String json = "{\"birdseye\":{\"enabled\":true,\"restream\":false,\"width\":1280,\"height\":720,\"mode\":\"objects\"}}";
        BirdseyeInfo info = FrigateJsonParser.parseBirdseyeFromConfig(json);
        assertTrue(info.isEnabled());
        assertFalse(info.isRestream());
        assertEquals(1280, info.getWidth());
        assertEquals(720, info.getHeight());
        assertEquals("objects", info.getMode());
    }

    @Test
    public void testParseEnabledWithRestreamAndContinuousMode() throws Exception {
        String json = "{\"birdseye\":{\"enabled\":true,\"restream\":true,\"width\":1920,\"height\":1080,\"mode\":\"CONTINUOUS\"}}";
        BirdseyeInfo info = FrigateJsonParser.parseBirdseyeFromConfig(json);
        assertTrue(info.isEnabled());
        assertTrue(info.isRestream());
        assertEquals(1920, info.getWidth());
        assertEquals(1080, info.getHeight());
        assertEquals("continuous", info.getMode());
    }

    @Test
    public void testParseDisabledOrMissingSection() throws Exception {
        BirdseyeInfo missing = FrigateJsonParser.parseBirdseyeFromConfig("{\"cameras\":{}}");
        assertFalse(missing.isEnabled());
        assertFalse(missing.isRestream());

        BirdseyeInfo disabled = FrigateJsonParser.parseBirdseyeFromConfig("{\"birdseye\":{\"enabled\":false,\"restream\":true}}");
        assertFalse(disabled.isEnabled());
        assertTrue(disabled.isRestream());
    }

    @Test
    public void testIsBirdseyeCameraMatcher() {
        assertTrue(BirdseyeInfo.isBirdseyeCamera("birdseye"));
        assertTrue(BirdseyeInfo.isBirdseyeCamera(" Birdseye "));
        assertFalse(BirdseyeInfo.isBirdseyeCamera("parking_devant"));
        assertFalse(BirdseyeInfo.isBirdseyeCamera(null));
    }

    @Test
    public void testWsTlsRelayAllowedPaths() {
        assertTrue(WsTlsRelay.isAllowedUpstreamWsPath("/live/mse/api/ws", ""));
        assertTrue(WsTlsRelay.isAllowedUpstreamWsPath("/frigate/live/mse/api/ws", "/frigate"));
        assertTrue(WsTlsRelay.isAllowedUpstreamWsPath("/live/jsmpeg/birdseye", ""));
        assertTrue(WsTlsRelay.isAllowedUpstreamWsPath("/frigate/live/jsmpeg/birdseye", "/frigate"));
        assertTrue(WsTlsRelay.isAllowedUpstreamWsPath("/live/jsmpeg/parking_devant", ""));

        assertFalse(WsTlsRelay.isAllowedUpstreamWsPath("/live/jsmpeg/", ""));
        assertFalse(WsTlsRelay.isAllowedUpstreamWsPath("/live/jsmpeg/../api/config", ""));
        assertFalse(WsTlsRelay.isAllowedUpstreamWsPath("/live/jsmpeg/birdseye/extra", ""));
        assertFalse(WsTlsRelay.isAllowedUpstreamWsPath("/api/config", ""));
        assertFalse(WsTlsRelay.isAllowedUpstreamWsPath("/ws", ""));
    }
}
