package io.github.tibohlami.ksplugins.frigate.api;

import io.github.tibohlami.ksplugins.frigate.config.FrigateConfig;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class CameraFilterTest {

    @Test
    public void testConfigIncludedCamerasAndAllowCheck() {
        FrigateConfig cfg = new FrigateConfig(null);
        assertTrue(cfg.getIncludedCameras().isEmpty());
        assertTrue(cfg.isCameraAllowed("parking_devant"));
        assertTrue(cfg.isCameraAllowed("indoor"));

        Map<String, Object> item1 = new LinkedHashMap<>();
        item1.put("camera", "parking_devant");
        Map<String, Object> item2 = new LinkedHashMap<>();
        item2.put("camera", "sonnette");
        cfg.updateFrom(Collections.singletonMap(
                FrigateConfig.KEY_INCLUDED_CAMERAS, Arrays.asList(item1, item2)));

        assertEquals(2, cfg.getIncludedCameras().size());
        assertTrue(cfg.isCameraAllowed("parking_devant"));
        assertTrue(cfg.isCameraAllowed("SONNETTE"));
        assertTrue(cfg.isCameraAllowed("birdseye"));
        assertFalse(cfg.isCameraAllowed("indoor"));
        assertFalse(cfg.isCameraAllowed(""));
        assertFalse(cfg.isCameraAllowed(null));
    }

    @Test
    public void testResolveEffectiveCameraFilter() {
        Set<String> empty = Collections.emptySet();
        Set<String> included = new LinkedHashSet<>(Arrays.asList("parking_devant", "sonnette"));

        assertEquals("", FrigateApiClient.resolveEffectiveCameraFilter(null, empty));
        assertEquals("sonnette", FrigateApiClient.resolveEffectiveCameraFilter("sonnette", empty));

        assertEquals("parking_devant,sonnette", FrigateApiClient.resolveEffectiveCameraFilter(null, included));
        assertEquals("parking_devant,sonnette", FrigateApiClient.resolveEffectiveCameraFilter("all", included));
        assertEquals("sonnette", FrigateApiClient.resolveEffectiveCameraFilter("sonnette", included));
        assertEquals("sonnette", FrigateApiClient.resolveEffectiveCameraFilter("indoor,sonnette", included));
        assertNull(FrigateApiClient.resolveEffectiveCameraFilter("indoor", included));
    }

    @Test
    public void testParseTrackedLabelsRespectsIncludedCameras() throws Exception {
        String cfgJson = "{"
                + "\"objects\":{\"track\":[\"person\"]},"
                + "\"cameras\":{"
                + "  \"parking_devant\":{\"objects\":{\"track\":[\"person\",\"car\"]}},"
                + "  \"indoor\":{\"objects\":{\"track\":[\"person\",\"cat\"]}}"
                + "}}";
        Set<String> onlyParking = Collections.singleton("parking_devant");
        List<String> labels = FrigateJsonParser.parseTrackedLabelsFromConfig(cfgJson, onlyParking);
        assertTrue(labels.contains("person"));
        assertTrue(labels.contains("car"));
        assertFalse(labels.contains("cat"));
    }
}
