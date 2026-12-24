package com.medroute.data;

import com.medroute.auth.AuthService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

@Component
public class DemoStaffSeeder implements ApplicationRunner {
    private static final System.Logger LOGGER = System.getLogger(DemoStaffSeeder.class.getName());

    private final AuthService authService;
    private final Environment environment;
    private final String hospitalEmail;
    private final String hospitalPassword;
    private final String controlEmail;
    private final String controlPassword;
    private final Integer hospitalId;

    public DemoStaffSeeder(
            AuthService authService,
            Environment environment,
            @Value("${demo.staff.hospital-email:desk.demo@medroute.local}") String hospitalEmail,
            @Value("${demo.staff.hospital-password:}") String hospitalPassword,
            @Value("${demo.staff.control-email:control.demo@medroute.local}") String controlEmail,
            @Value("${demo.staff.control-password:}") String controlPassword,
            @Value("${demo.staff.hospital-id:}") String hospitalId) {
        this.authService = authService;
        this.environment = environment;
        this.hospitalEmail = hospitalEmail;
        this.hospitalPassword = hospitalPassword;
        this.controlEmail = controlEmail;
        this.controlPassword = controlPassword;
        this.hospitalId = parseHospitalId(hospitalId);
    }

    @Override
    public void run(ApplicationArguments args) {
        boolean dev = environment.acceptsProfiles(Profiles.of("dev"));
        if (!dev) return;
        var hospital = authService.ensureDemoStaff(hospitalEmail, hospitalPassword,
                "Demo Hospital Desk", "HOSPITAL_DESK", hospitalId, true);
        var control = authService.ensureDemoStaff(controlEmail, controlPassword,
                "Demo Control Room", "CONTROL_ROOM", null, true);
        if (hospital != null && hospital.demo()) {
            LOGGER.log(System.Logger.Level.INFO,
                    "Development demo Hospital Desk account is available: {0}", hospitalEmail);
        }
        if (control != null && control.demo()) {
            LOGGER.log(System.Logger.Level.INFO,
                    "Development demo Control Room account is available: {0}", controlEmail);
        }
    }

    private static Integer parseHospitalId(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            int id = Integer.parseInt(value);
            return id > 0 ? id : null;
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("DEMO_HOSPITAL_ID must be a positive integer", exception);
        }
    }
}
