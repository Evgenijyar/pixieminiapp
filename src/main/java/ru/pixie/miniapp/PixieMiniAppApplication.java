package ru.pixie.miniapp;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class PixieMiniAppApplication {

    public static void main(String[] args) {
        SpringApplication.run(PixieMiniAppApplication.class, args);
    }
}
