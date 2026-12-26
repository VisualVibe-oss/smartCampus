package com.example.demo.postgres;

import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.WebApplicationType;

import com.example.demo.DemoApplication;

/** Démarre l'application complète (profil postgres) sur une base jetable précise. */
public final class ApplicationOnDatabase {

    private ApplicationOnDatabase() {
    }

    public static ConfigurableApplicationContext start(IsolatedDatabase database) {
        // Les arguments de ligne de commande ont la priorité sur application.properties (URL H2 par défaut).
        return new SpringApplicationBuilder(DemoApplication.class)
                .web(WebApplicationType.SERVLET)
                .profiles("postgres")
                .run("--server.port=0",
                        "--spring.main.banner-mode=off",
                        "--spring.datasource.url=" + database.url(),
                        "--spring.datasource.username=" + database.username(),
                        "--spring.datasource.password=" + database.password());
    }
}
