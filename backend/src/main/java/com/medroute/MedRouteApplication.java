package com.medroute;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class MedRouteApplication {
    public static final String APP_NAME = "MedRoute";

    public static void main(String[] args) {
        SpringApplication.run(MedRouteApplication.class, args);
    }
}
