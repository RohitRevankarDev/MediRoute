package com.medroute.model;

import java.util.List;

public record CityGraphData(
        List<Junction> junctions,
        List<Road> roads,
        List<Facility> facilities,
        List<HospitalCapacity> hospitalCapacities,
        List<SupplyHub> supplyHubs,
        List<SupplyInventory> supplyInventory,
        List<FleetUnit> fleetUnits) {

    public record Junction(int id, String name, String zone, double lat, double lng) {
    }

    public record Road(
            int id,
            int fromId,
            int toId,
            String name,
            String roadType,
            double distanceKm,
            double baseMins,
            double trafficMultiplier,
            boolean isBlocked,
            List<List<Double>> geometry) {
    }

    public record Facility(
            int id,
            String name,
            Enums.FacilityType facilityType,
            String zone,
            int junctionId,
            String phone,
            boolean is24x7,
            String lastReportedAt) {
    }

    public record HospitalCapacity(int facilityId, int traumaLevel, int icuBeds, int generalBeds) {
    }

    public record SupplyHub(int facilityId, double avgPrepMins, boolean hasColdChain) {
    }

    public record SupplyInventory(int facilityId, String itemCode, Enums.ItemCategory itemCategory, int qtyAvailable) {
    }

    public record FleetUnit(
            int id,
            String callSign,
            Enums.UnitClass unitClass,
            boolean hasColdChain,
            String homeZone,
            int currentJunctionId,
            Enums.UnitStatus status) {
    }
}
