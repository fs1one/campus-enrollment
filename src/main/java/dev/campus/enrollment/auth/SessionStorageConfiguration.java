package dev.campus.enrollment.auth;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.session.data.redis.config.annotation.web.http.EnableRedisHttpSession;
import org.springframework.session.jdbc.config.annotation.web.http.EnableJdbcHttpSession;

/** Explicit selection prevents the Redis dependency from changing the local default. */
public final class SessionStorageConfiguration {
    private SessionStorageConfiguration() {}

    @Configuration(proxyBeanMethods=false)
    @ConditionalOnProperty(name="enrollment.session.store",havingValue="jdbc",matchIfMissing=true)
    @EnableJdbcHttpSession(maxInactiveIntervalInSeconds=7200)
    static class Jdbc {}

    @Configuration(proxyBeanMethods=false)
    @ConditionalOnProperty(name="enrollment.session.store",havingValue="redis")
    @EnableRedisHttpSession(maxInactiveIntervalInSeconds=7200,redisNamespace="campus:session")
    static class Redis {}
}
