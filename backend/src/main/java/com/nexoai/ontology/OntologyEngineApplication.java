package com.nexoai.ontology;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.resilience.annotation.EnableResilientMethods;

@SpringBootApplication
@EnableResilientMethods
public class OntologyEngineApplication {

    public static void main(String[] args) {
        SpringApplication.run(OntologyEngineApplication.class, args);
    }
}
