package messy;
import java.util.*;
import org.springframework.web.bind.annotation.*;
/** Secrets that only the parameter they are passed to gives away. */
@RestController class DemoApi {
    private final Accounts accounts; DemoApi(Accounts accounts) { this.accounts = accounts; }
    @PostMapping("/demo") void demo(boolean big) {
        String customer = "FAKE-customer", place = "KEEP-place";
        accounts.open(new HashMap<String, List<String>>(), "KEEP-mail", "FAKE-passed");
        accounts.open(Map.of("a", "b"),
                place, big ? "FAKE-either" : "FAKE-or");
        accounts.open(null, "KEEP-second", customer);
        accounts.open("KEEP-overload", 1); new Badge("KEEP-owner", "FAKE-constructor"); new Badge("KEEP-only"); new Pass(); List<String> names = new ArrayList<>(); names.add("KEEP-common");
    }
}
@org.springframework.stereotype.Component class Accounts {
    void open(Map<String, List<String>> options, String mail, @Deprecated(since = "a, (b") final String password) { if (mail == null) throw new IllegalStateException(mail); }
    void open(String place, int size) { if (size == 0) throw new IllegalStateException(place); }
}
class Vault { void add(String token) { if (token == null) throw new IllegalStateException(); } }
class Pass extends Badge { Pass() { super("KEEP-parent", "FAKE-super"); } }
class Badge {
    Badge(String owner, String token) { if (token == null) throw new IllegalStateException(owner); }
    Badge(String owner) { this(owner, "FAKE-this"); }
}
