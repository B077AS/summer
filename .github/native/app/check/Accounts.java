package check;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.security.Passwords;
import io.github.b077as.summer.security.User;
import io.github.b077as.summer.security.UserStore;

import java.util.Optional;

@Component
public class Accounts implements UserStore {
    record Account(String id, String passwordHash) implements User { }

    private final Account ann = new Account("ann", Passwords.hash(Main.PASSWORD));

    @Override public Optional<Account> byId(String id) { return id.equals("ann") ? Optional.of(ann) : Optional.empty(); }

    @Override public Optional<Account> byLogin(String login) { return byId(login); }
}
