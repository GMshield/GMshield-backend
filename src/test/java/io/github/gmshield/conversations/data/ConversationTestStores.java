package io.github.gmshield.conversations.data;

import io.github.gmshield.limits.data.InMemoryUsageStore;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** The conversation tables (references, searches, rule checks and balance checks included) and the usage table in memory, for Spring tests that run without PostgreSQL. */
@TestConfiguration(proxyBeanMethods = false)
public class ConversationTestStores {

    @Bean
    @Primary
    InMemoryConversationStore inMemoryConversations() {
        return new InMemoryConversationStore();
    }

    @Bean
    @Primary
    InMemoryTurnReferenceStore inMemoryTurnReferences() {
        return new InMemoryTurnReferenceStore();
    }

    @Bean
    @Primary
    InMemorySearchStore inMemorySearches() {
        return new InMemorySearchStore();
    }

    @Bean
    @Primary
    InMemoryRuleCheckStore inMemoryRuleChecks() {
        return new InMemoryRuleCheckStore();
    }

    @Bean
    @Primary
    InMemoryBalanceCheckStore inMemoryBalanceChecks() {
        return new InMemoryBalanceCheckStore();
    }

    @Bean
    @Primary
    InMemoryUsageStore inMemoryUsage() {
        return new InMemoryUsageStore();
    }
}
