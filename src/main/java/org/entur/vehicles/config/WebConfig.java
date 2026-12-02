package org.entur.vehicles.config;

import org.springframework.boot.tomcat.ConfigurableTomcatWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

@Configuration
public class WebConfig {

    @Bean
    public CorsFilter corsFilter() {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        CorsConfiguration config = new CorsConfiguration().applyPermitDefaultValues();
        source.registerCorsConfiguration("/**", config);
        return new CorsFilter(source);
    }

    /**
     * Tomcat rejects requests with more than 10 Accept-Language entries by default. Spring's
     * RequestContextFilter reads the locale on every request, so such a request failed with a 500
     * before reaching the application. The locale is never used here; 50 lets real clients through
     * while keeping a bound on the parsing.
     * <p>
     * Since Spring Boot 4.1.3, Boot's own Tomcat customizer (order 0) sets the limit from
     * server.tomcat.max-locale-count, default 10. Order 1 makes this one run after it.
     */
    @Bean
    public AcceptLanguageLimit acceptLanguageLimit() {
        return new AcceptLanguageLimit();
    }

    static class AcceptLanguageLimit
            implements WebServerFactoryCustomizer<ConfigurableTomcatWebServerFactory>, Ordered {

        @Override
        public void customize(ConfigurableTomcatWebServerFactory factory) {
            factory.addConnectorCustomizers(connector -> connector.setMaxLocaleCount(50));
        }

        @Override
        public int getOrder() {
            return 1;
        }
    }
}