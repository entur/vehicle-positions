package org.entur.vehicles;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class Application {

    /** Avro 1.12.2 and later only reads classes from trusted packages. */
    static final String AVRO_SERIALIZABLE_PACKAGES = "org.apache.avro.SERIALIZABLE_PACKAGES";

    public static void main(String[] args) {
        // Must be set before Avro loads: it reads the property once.
        if (System.getProperty(AVRO_SERIALIZABLE_PACKAGES) == null) {
            System.setProperty(AVRO_SERIALIZABLE_PACKAGES, "org.entur.avro.realtime.siri.model");
        }
        SpringApplication.run(Application.class, args);
    }
}