package io.github.gmshieldfixtures.administrators.administration.service;

import io.github.gmshieldfixtures.administrators.accounts.service.Accounts;

/** Fixture: allowed. */
public class ReadsAccounts {

    public String read(Accounts source) {
        return source.read();
    }
}
