package de.raindancer118.shelved.account;

import de.raindancer118.shelved.library.AccountPrincipal;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Logs an account out everywhere, so a new password also locks out whoever knew the old one. */
@Component
public class Sessions {

    private final FindByIndexNameSessionRepository<?> repository;

    public Sessions(FindByIndexNameSessionRepository<?> repository) {
        this.repository = repository;
    }

    /** @param keep id of the session that may stay, or null */
    public void end(UUID accountId, String keep) {
        repository.findByPrincipalName(new AccountPrincipal(accountId).getName()).keySet().stream()
                .filter(id -> !id.equals(keep)).forEach(repository::deleteById);
    }
}
