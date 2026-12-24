package com.medroute.model;

public final class Enums {
    private Enums() {
    }

    public enum UnitClass {
        ALS_AMB,
        BLS_AMB,
        MED_COURIER
    }

    public enum UnitStatus {
        IDLE,
        EN_ROUTE_PICKUP,
        EN_ROUTE_DEST,
        OFFLINE
    }

    public enum FacilityType {
        HOSPITAL,
        CLINIC,
        BLOOD_BANK,
        PHARMACY
    }

    public enum ItemCategory {
        BLOOD,
        MED_CRITICAL,
        MED_ROUTINE
    }

    public enum RequestType {
        EMERGENCY,
        TRANSFER,
        BLOOD_STAT,
        MED_ROUTINE
    }

    public enum PriorityTier {
        P1,
        P2,
        P3,
        P4
    }

    public enum EngineMode {
        NAIVE,
        DIJKSTRA,
        ASTAR
    }
}
