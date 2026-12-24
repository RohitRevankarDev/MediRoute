package com.medroute.routing;

import com.medroute.model.Enums;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RealPlacesLookupServiceTest {
    private final RealPlacesLookupService service =
            new RealPlacesLookupService(JsonMapper.builder().build());

    @Test
    void parsesNamedAndCenteredHospitalsWithCapabilityAndRadiusMetadata() throws Exception {
        String response = """
                {
                  "elements": [
                    {
                      "type": "way",
                      "id": 123,
                      "center": {"lat": 15.3647, "lon": 75.1240},
                      "tags": {
                        "amenity": "hospital",
                        "name": "Hubballi City Hospital",
                        "healthcare:speciality": "emergency;trauma",
                        "addr:city": "Hubballi",
                        "contact:phone": "+91 00000 00000"
                      }
                    },
                    {
                      "type": "node",
                      "id": 124,
                      "lat": 15.3600,
                      "lon": 75.1200,
                      "tags": {"healthcare": "clinic", "name": "Local Clinic"}
                    }
                  ]
                }
                """;

        List<RealPlace> places = service.parseResponse(response, 15);

        assertEquals(2, places.size());
        assertEquals("way/123", places.getFirst().id());
        assertEquals("Hubballi City Hospital", places.getFirst().name());
        assertEquals(Enums.FacilityType.HOSPITAL, places.getFirst().facilityType());
        assertEquals("TRAUMA_ER", places.getFirst().capabilityTier());
        assertEquals("OVERPASS", places.getFirst().source());
        assertEquals(15, places.getFirst().expandedSearchRadiusKm());
        assertEquals("node/124", places.get(1).id());
        assertEquals(Enums.FacilityType.CLINIC, places.get(1).facilityType());
    }

    @Test
    void rejectsCoordinatesOutsideIndiaFriendlyLatitudeLongitudeRangesBeforeLookup() {
        assertThrows(IllegalArgumentException.class,
                () -> service.findNearby(91, 75, "emergency"));
        assertThrows(IllegalArgumentException.class,
                () -> service.findNearby(15, 181, "emergency"));
    }
}
