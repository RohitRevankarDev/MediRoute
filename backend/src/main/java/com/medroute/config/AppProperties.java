package com.medroute.config;

import com.medroute.MedRouteApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public class AppProperties {
    private String brandName = MedRouteApplication.APP_NAME;
    private String cityGraphPath = "data/city_graph.json";
    private boolean demoFleetEnabled;
    private boolean demoToolsEnabled;
    private int hospitalResponseTimeoutSeconds = 90;
    private int demoDriveDurationSeconds = 75;
    private int arrivalGeofenceMeters = 20;
    private int demoFareBaseInr = 100;
    private int demoFarePerKmInr = 15;
    private int demoSimSpeedMultiplier = 1;
    private boolean demoOtpEnabled = true;
    private int extendedEtaThresholdSeconds = 900;
    private double extendedEtaThresholdKm = 8.0;

    public String getBrandName() {
        return brandName;
    }

    public void setBrandName(String brandName) {
        this.brandName = brandName;
    }

    public String getCityGraphPath() {
        return cityGraphPath;
    }

    public void setCityGraphPath(String cityGraphPath) {
        this.cityGraphPath = cityGraphPath;
    }

    public boolean isDemoFleetEnabled() {
        return demoFleetEnabled;
    }

    public void setDemoFleetEnabled(boolean demoFleetEnabled) {
        this.demoFleetEnabled = demoFleetEnabled;
    }

    public boolean isDemoToolsEnabled() {
        return demoToolsEnabled;
    }

    public void setDemoToolsEnabled(boolean demoToolsEnabled) {
        this.demoToolsEnabled = demoToolsEnabled;
    }

    public int getHospitalResponseTimeoutSeconds() {
        return hospitalResponseTimeoutSeconds;
    }

    public void setHospitalResponseTimeoutSeconds(int hospitalResponseTimeoutSeconds) {
        if (hospitalResponseTimeoutSeconds < 1) {
            throw new IllegalArgumentException("Hospital response timeout must be at least one second");
        }
        this.hospitalResponseTimeoutSeconds = hospitalResponseTimeoutSeconds;
    }

    public int getDemoDriveDurationSeconds() {
        return demoDriveDurationSeconds;
    }

    public void setDemoDriveDurationSeconds(int demoDriveDurationSeconds) {
        if (demoDriveDurationSeconds < 30) {
            throw new IllegalArgumentException("Demo drive duration must be at least 30 seconds");
        }
        this.demoDriveDurationSeconds = demoDriveDurationSeconds;
    }

    public int getArrivalGeofenceMeters() {
        return arrivalGeofenceMeters;
    }

    public void setArrivalGeofenceMeters(int arrivalGeofenceMeters) {
        if (arrivalGeofenceMeters < 1) {
            throw new IllegalArgumentException("Arrival geofence must be at least one meter");
        }
        this.arrivalGeofenceMeters = arrivalGeofenceMeters;
    }

    public int getDemoFareBaseInr() {
        return demoFareBaseInr;
    }

    public void setDemoFareBaseInr(int demoFareBaseInr) {
        if (demoFareBaseInr < 0) {
            throw new IllegalArgumentException("Demo fare base cannot be negative");
        }
        this.demoFareBaseInr = demoFareBaseInr;
    }

    public int getDemoFarePerKmInr() {
        return demoFarePerKmInr;
    }

    public void setDemoFarePerKmInr(int demoFarePerKmInr) {
        if (demoFarePerKmInr < 0) {
            throw new IllegalArgumentException("Demo fare per kilometer cannot be negative");
        }
        this.demoFarePerKmInr = demoFarePerKmInr;
    }

    public int getDemoSimSpeedMultiplier() {
        return demoSimSpeedMultiplier;
    }

    public boolean isDemoOtpEnabled() {
        return demoOtpEnabled;
    }

    public void setDemoOtpEnabled(boolean demoOtpEnabled) {
        this.demoOtpEnabled = demoOtpEnabled;
    }

    public void setDemoSimSpeedMultiplier(int demoSimSpeedMultiplier) {
        if (!java.util.Set.of(1, 2, 5, 6, 12, 25).contains(demoSimSpeedMultiplier)) {
            throw new IllegalArgumentException("Demo simulation speed must be 1, 2, 5, 6, 12, or 25");
        }
        this.demoSimSpeedMultiplier = demoSimSpeedMultiplier;
    }

    public int getExtendedEtaThresholdSeconds() {
        return extendedEtaThresholdSeconds;
    }

    public void setExtendedEtaThresholdSeconds(int extendedEtaThresholdSeconds) {
        if (extendedEtaThresholdSeconds < 1) {
            throw new IllegalArgumentException("Extended ETA threshold must be positive");
        }
        this.extendedEtaThresholdSeconds = extendedEtaThresholdSeconds;
    }

    public double getExtendedEtaThresholdKm() {
        return extendedEtaThresholdKm;
    }

    public void setExtendedEtaThresholdKm(double extendedEtaThresholdKm) {
        if (!Double.isFinite(extendedEtaThresholdKm) || extendedEtaThresholdKm <= 0) {
            throw new IllegalArgumentException("Extended ETA distance threshold must be positive");
        }
        this.extendedEtaThresholdKm = extendedEtaThresholdKm;
    }

    public boolean isExtendedEta(int etaSeconds, double distanceKm) {
        return etaSeconds >= extendedEtaThresholdSeconds || distanceKm >= extendedEtaThresholdKm;
    }
}
