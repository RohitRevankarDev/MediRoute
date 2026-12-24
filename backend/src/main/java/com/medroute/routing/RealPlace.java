package com.medroute.routing;

import com.medroute.model.Enums;

public record RealPlace(
        String id,
        String name,
        Enums.FacilityType facilityType,
        double lat,
        double lng,
        String phone,
        String address,
        int expandedSearchRadiusKm,
        String capabilityTier,
        String source) {
}
