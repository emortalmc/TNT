package dev.emortal.tnt.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Predicate;

/**
 * Makes tnt worlds share one paper world config instead of loading one per world
 */
public interface SharedWorldConfig {
    Logger LOGGER = LoggerFactory.getLogger(SharedWorldConfig.class);

    /**
     * @param isTntWorld whether the world key (namespace:path) is a tnt world (loading or loaded)
     * @return false if it couldn't be installed (e.g. unsupported fork or JVM disallowing final field mutation),
     *         in which case worlds load their config as usual
     */
    boolean install(Predicate<String> isTntWorld);

    void uninstall();
}
