package messy;
import java.util.*;
import lombok.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
/** Shapes from ThingsBoard: one call with many implementations, and types only Lombok knows. */
@RestController @Slf4j @RequiredArgsConstructor class ManyApi {
    private final JdbcTemplate jdbc; private final Map<String, Channel> channels;
    @PostMapping("/notify") void send(@RequestBody Note n) { channels.get(n.getKind().name().toLowerCase()).deliver(n); for (HasTitle t : List.<HasTitle>of()) t.title(); }
    @PostMapping("/chain") String chain(@RequestBody Note n) {
        Runnable r = new Runnable() { public void run() { log.info("in {}", n.getTags().entrySet().stream().map(e -> e.getValue().trim()).toList()); } }; r.run();
        var b = Note.builder(); b.text("x"); Label l = Label.make().kind(Kind.B).done();
        return b.kind(l.getKind()).build().getTags().values().iterator().next().concat(new Pair(1, "z").getName());
    }
    @GetMapping("/view") String view(Row row) { return row.getTitle(); }
}
enum Kind { A, B }
@Getter class Note { private Kind kind; private Map<String, String> tags; private String text; @Builder Note(Kind kind, String text) { } }
@Data @Builder(builderMethodName = "make", buildMethodName = "done") class Label { private Kind kind; }
@Value class Pair { int id; String name; }
interface Row { String getTitle(); Long getId(); }
interface HasTitle { String title(); }
interface Channel { void deliver(Note n); }
@org.springframework.stereotype.Component class Mail implements Channel, HasTitle { JdbcTemplate jdbc; public void deliver(Note n) { jdbc.update("insert into MAIL values (1)"); } public String title() { return "Mail"; } }
@org.springframework.stereotype.Component class Sms implements Channel, HasTitle { JdbcTemplate jdbc; public void deliver(Note n) { jdbc.update("insert into SMS values (1)"); } public String title() { return "Sms"; } }
@org.springframework.stereotype.Component class Push implements Channel, HasTitle { public void deliver(Note n) { if (n == null) throw new IllegalArgumentException("Nothing to send"); } public String title() { return "Push"; } }
@org.springframework.stereotype.Component class Slack implements Channel, HasTitle { public void deliver(Note n) {  } public String title() { return "Slack"; } }
@org.springframework.stereotype.Component class Teams implements Channel, HasTitle { public void deliver(Note n) {  } public String title() { return "Teams"; } }
@org.springframework.stereotype.Component class Fax implements Channel, HasTitle { public void deliver(Note n) {  } public String title() { return "Fax"; } }
@org.springframework.stereotype.Component class Letter implements Channel, HasTitle { public void deliver(Note n) {  } public String title() { return "Letter"; } }
@org.springframework.stereotype.Component class Phone implements Channel, HasTitle { public void deliver(Note n) {  } public String title() { return "Phone"; } }
@org.springframework.stereotype.Component class Pager implements Channel, HasTitle { public void deliver(Note n) {  } public String title() { return "Pager"; } }
