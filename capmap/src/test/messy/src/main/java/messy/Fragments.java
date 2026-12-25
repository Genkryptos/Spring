package messy;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.web.bind.annotation.*;

// A Spring Data repository gets the methods of its fragments from classes of the project, found by their name.
class Ticket { }
interface TicketSearch { List<Ticket> open(String who); }
interface TicketCount { long total(); }
interface Audited { void audit(String what); }
interface TicketStore extends JpaRepository<Ticket, Long>, TicketSearch, TicketCount, Audited { List<Ticket> findByOwner(String owner); }
class TicketSearchImpl implements TicketSearch {
    public List<Ticket> open(String who) { return newestFirst(who); }
    private List<Ticket> newestFirst(String who) { if (who == null) throw new IllegalArgumentException("who"); return null; }
}
// Two classes have audit(): the one with the right name runs
class AuditedImpl implements Audited { public void audit(String what) { } }
class SilentAudit implements Audited { public void audit(String what) { } }
// Replaces the whole repository, for example in a demo. Not a fragment, so nothing is known to run total()
class TicketStoreInMemory implements TicketStore { public long total() { return 0; } public List<Ticket> open(String who) { return null; } public void audit(String what) { } public List<Ticket> findByOwner(String owner) { return null; } }
@RestController class TicketApi {
    private final TicketStore store; TicketApi(TicketStore store) { this.store = store; }
    @GetMapping("/tickets/open") List<Ticket> open(String who) { return store.open(who); }
    @PostMapping("/tickets/audit") void audit() { store.audit("seen"); }
    @GetMapping("/tickets/total") long total() { return store.total(); }
    @GetMapping("/tickets/mine") List<Ticket> mine(String who) { return store.findByOwner(who); }
}
