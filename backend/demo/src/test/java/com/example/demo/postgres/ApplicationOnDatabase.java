package com.example.demo.postgres;

import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.example.demo.DemoApplication;

/** Démarre l'application complète (profil postgres + profils/arguments optionnels) sur une base jetable précise. */
public final class ApplicationOnDatabase {

    private ApplicationOnDatabase() {
    }

    public static ConfigurableApplicationContext start(IsolatedDatabase database) {
        return start(database, List.of("postgres"));
    }

    public static ConfigurableApplicationContext start(
            IsolatedDatabase database, List<String> profiles, String... extraArgs) {
        return startWithUrl(database.url(), database.username(), database.password(), profiles, extraArgs);
    }

    public static ConfigurableApplicationContext startWithUrl(
            String jdbcUrl, String username, String password, List<String> profiles, String... extraArgs) {
        List<String> args = new ArrayList<>();
        args.add("--server.port=0");
        args.add("--spring.main.banner-mode=off");
        args.add("--spring.datasource.url=" + jdbcUrl);
        args.add("--spring.datasource.username=" + username);
        args.add("--spring.datasource.password=" + password);
        args.addAll(List.of(extraArgs));

        // Les arguments de ligne de commande ont la priorité sur application.properties (URL H2 par défaut).
        return new SpringApplicationBuilder(DemoApplication.class)
                .web(WebApplicationType.SERVLET)
                .profiles(profiles.toArray(String[]::new))
                .run(args.toArray(String[]::new));
    }
}
