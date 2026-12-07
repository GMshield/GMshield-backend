package io.github.gmshield.exports.data;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** The data export's store in memory (Story 8.6 part B), for Spring tests that run without PostgreSQL. */
@TestConfiguration(proxyBeanMethods = false)
public class ExportTestStores {

    @Bean
    @Primary
    InMemoryDataExportStore inMemoryDataExports() {
        return new InMemoryDataExportStore();
    }
}
