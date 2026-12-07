package io.github.ralfbattenfeld.test.bootable.extension.runtime;

import java.time.Instant;

import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;

/**
 * CDI bean that is created when the deployment of this module is started inside the bootable JAR. It marks the point at
 * which the Jakarta CDI container of the runtime deployment became active.
 */
@ApplicationScoped
public class RuntimeStartupBean {

    private Instant startedAt;

    @PostConstruct
    private void init() {
        startedAt = Instant.now();
    }

    public Instant getStartedAt() {
        return startedAt;
    }
}
