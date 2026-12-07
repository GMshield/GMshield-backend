package io.github.gmshield.accounts.service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The local list of passwords known from breaches (Story 8.1, Q1: a local list, no outbound call): about 100,000
 * passwords of at least 12 characters from SecLists (MIT; source and license in {@code accounts/NOTICE}), shipped
 * gzipped as {@value #RESOURCE}. Read once, at the first check; the comparison ignores case.
 */
@Component
class BreachedPasswords {

    static final String RESOURCE = "/accounts/breached-passwords.txt.gz";
    private static final Logger log = LoggerFactory.getLogger(BreachedPasswords.class);

    private volatile Set<String> passwords;

    boolean contains(String password) {
        return list().contains(password.toLowerCase(Locale.ROOT));
    }

    int size() {
        return list().size();
    }

    private Set<String> list() {
        Set<String> loaded = passwords;
        if (loaded == null) {
            synchronized (this) {
                loaded = passwords;
                if (loaded == null) {
                    loaded = read();
                    passwords = loaded;
                    log.atInfo().addKeyValue("count", loaded.size()).log("accounts.breached_passwords_loaded");
                }
            }
        }
        return loaded;
    }

    private static Set<String> read() {
        try (InputStream resource = BreachedPasswords.class.getResourceAsStream(RESOURCE)) {
            if (resource == null) {
                throw new IllegalStateException("the breached password list is missing: " + RESOURCE);
            }
            Set<String> set = new HashSet<>(150_000);
            try (BufferedReader lines = new BufferedReader(new InputStreamReader(new GZIPInputStream(resource),
                    StandardCharsets.UTF_8))) {
                for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                    if (!line.isEmpty()) {
                        set.add(line.toLowerCase(Locale.ROOT));
                    }
                }
            }
            return Set.copyOf(set);
        } catch (IOException unreadable) {
            throw new UncheckedIOException("the breached password list cannot be read", unreadable);
        }
    }
}
