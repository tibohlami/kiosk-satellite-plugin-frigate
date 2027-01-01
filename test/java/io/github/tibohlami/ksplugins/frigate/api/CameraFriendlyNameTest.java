package io.github.tibohlami.ksplugins.frigate.api;

import io.github.tibohlami.ksplugins.frigate.config.FrigateConfig;
import io.github.tibohlami.ksplugins.frigate.model.FrigateCamera;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class CameraFriendlyNameTest {

    @Test
    public void testFormatNameCapitalizesWordsAndPreservesAcronyms() {
        assertEquals("Front Door", FrigateCamera.formatName("front_door"));
        assertEquals("Front Door", FrigateCamera.formatName("front-door"));
        assertEquals("Front Door", FrigateCamera.formatName("front__door"));
        assertEquals("Front Door", FrigateCamera.formatName("__front_door__"));
        assertEquals("PTZ Cam", FrigateCamera.formatName("PTZ_cam"));
        assertEquals("Sonnette", FrigateCamera.formatName("sonnette"));
        assertEquals("", FrigateCamera.formatName("___"));
        assertEquals("", FrigateCamera.formatName("   "));
        assertEquals("", FrigateCamera.formatName(null));
    }

    @Test
    public void testCameraConstructorPrefersTrimmedFriendlyName() {
        FrigateCamera explicit = new FrigateCamera("front_door", "  Main Entrance  ", 15.0, 5.0, true);
        assertEquals("Main Entrance", explicit.getFriendlyName());

        FrigateCamera blank = new FrigateCamera("front_door", "   ", 15.0, 5.0, true);
        assertEquals("Front Door", blank.getFriendlyName());

        FrigateCamera missing = new FrigateCamera("back_yard", null, 15.0, 5.0, true);
        assertEquals("Back Yard", missing.getFriendlyName());
    }

    @Test
    public void testParseCameraFriendlyNamesFromConfig() throws Exception {
        String cfgJson = "{"
                + "\"cameras\":{"
                + "  \"front_door\":{\"friendly_name\":\"Main Entrance\"},"
                + "  \"back_yard\":{\"friendly_name\":null},"
                + "  \"garage\":{\"friendly_name\":\"   \"},"
                + "  \"porch\":{\"friendly_name\":false},"
                + "  \"patio\":{\"friendly_name\":{}},"
                + "  \"driveway\":{},"
                + "  \"_replay_front_door\":{\"friendly_name\":\"Replay\"}"
                + "}}";

        Map<String, String> names = FrigateJsonParser.parseCameraFriendlyNamesFromConfig(cfgJson);
        assertEquals(1, names.size());
        assertEquals("Main Entrance", names.get("front_door"));
        assertFalse(names.containsKey("back_yard"));
        assertFalse(names.containsKey("garage"));
        assertFalse(names.containsKey("porch"));
        assertFalse(names.containsKey("patio"));
        assertFalse(names.containsKey("driveway"));
        assertFalse(names.containsKey("_replay_front_door"));

        assertTrue(FrigateJsonParser.parseCameraFriendlyNamesFromConfig(null).isEmpty());
        assertTrue(FrigateJsonParser.parseCameraFriendlyNamesFromConfig("   ").isEmpty());
        assertTrue(FrigateJsonParser.parseCameraFriendlyNamesFromConfig("{}").isEmpty());
    }

    @Test
    public void testParseCamerasFromStatsAppliesFriendlyNames() throws Exception {
        String statsJson = "{"
                + "\"cameras\":{"
                + "  \"front_door\":{\"camera_fps\":15.0,\"detection_fps\":5.0},"
                + "  \"back_yard\":{\"camera_fps\":10.0,\"detection_fps\":2.0}"
                + "}}";
        String cfgJson = "{"
                + "\"cameras\":{"
                + "  \"front_door\":{\"friendly_name\":\"Main Entrance\"},"
                + "  \"back_yard\":{\"friendly_name\":null}"
                + "}}";

        Map<String, String> friendlyNames = FrigateJsonParser.parseCameraFriendlyNamesFromConfig(cfgJson);
        List<FrigateCamera> cameras = FrigateJsonParser.parseCamerasFromStats(statsJson, friendlyNames);

        assertEquals(2, cameras.size());
        FrigateCamera frontDoor = null;
        FrigateCamera backYard = null;
        for (FrigateCamera cam : cameras) {
            if ("front_door".equals(cam.getName())) frontDoor = cam;
            if ("back_yard".equals(cam.getName())) backYard = cam;
        }
        assertNotNull(frontDoor);
        assertNotNull(backYard);
        assertEquals("Main Entrance", frontDoor.getFriendlyName());
        assertEquals("Back Yard", backYard.getFriendlyName());
    }

    @Test
    public void testApiClientGetCameraFriendlyNameFallbackCacheAndReset() throws Exception {
        FrigateApiClient client = new FrigateApiClient(new FrigateConfig(null));
        try {
            assertFalse(client.hasCachedCameraFriendlyNames());
            assertEquals("Front Door", client.getCameraFriendlyName("front_door"));
            assertEquals("", client.getCameraFriendlyName(""));
            assertEquals("", client.getCameraFriendlyName(null));

            String cfgJson = "{\"cameras\":{\"front_door\":{\"friendly_name\":\"Main Entrance\"}}}";
            client.cacheConfigMetadataQuietly(cfgJson);

            assertTrue(client.hasCachedCameraFriendlyNames());
            assertEquals("Main Entrance", client.getCameraFriendlyName("front_door"));
            assertEquals("Main Entrance", client.getCameraFriendlyName("FRONT_DOOR"));
            assertEquals("Back Yard", client.getCameraFriendlyName("back_yard"));

            client.resetCachedBirdseyeInfo();
            assertFalse(client.hasCachedCameraFriendlyNames());
            assertEquals("Front Door", client.getCameraFriendlyName("front_door"));

            // Stale generation or mismatched URL must not overwrite cache after reset
            long staleGen = client.getConfigCacheGenerationForTesting();
            client.resetCachedBirdseyeInfo();
            client.cacheConfigMetadataIfCurrent(staleGen, new FrigateConfig(null).getFrigateUrl(), cfgJson);
            assertFalse(client.hasCachedCameraFriendlyNames());
            assertEquals("Front Door", client.getCameraFriendlyName("front_door"));
        } finally {
            client.shutdown();
        }
    }
}
