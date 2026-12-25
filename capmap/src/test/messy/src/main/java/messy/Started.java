package messy;

import java.util.*;
import org.aspectj.lang.annotation.*;
import org.missing.CommandLineRunner;
import org.missing.Converter;
import org.missing.Processor;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;
import static messy.Keys.HELLO;

// Code that runs although no code of the project calls it. Everything called dead... or unused... never runs and must be reported.
@Component class Loader implements CommandLineRunner {                      // its author left out @Override
    public void run(String... args) { load(); refresh(); }
    public void refresh() { }                                             // called by the project, so no library is needed to explain it
    @PreDestroy void close() { }
    private void load() { }
    private void deadLoader() { }
}
class Token implements Converter { public Object convert(Object o) { return claims(o); } private Object claims(Object o) { return o; } }
class Careful implements Converter { @Override public Object convert(Object o) { return o; } public void deadBesideOverride() { } }
class NeverMade implements Converter { public Object convert(Object o) { return deadBehindNeverMade(o); } private Object deadBehindNeverMade(Object o) { return o; } }
@Entity class Entry { @PrePersist private void stamp() { now(); } private void now() { } void deadEntry() { } }
@Aspect @Component class Watch { @AfterReturning("execution(* messy.Work.one(..))") public void after() { count(); } private void count() { } }
@Aspect class WatchOff { @Before("execution(* messy.Work.one(..))") public void before() { } }
class Keys { static final String HELLO = key("hello"); private static String key(String s) { return s; } static String deadKey() { return ""; } }
class OldKeys { static final String BYE = deadOldKey("bye"); private static String deadOldKey(String s) { return s; } }
class Upper implements Processor { @Override public Object execute(Object o) { return fail(o); } private Object fail(Object o) { return o; } }
class Processors {
    private static final Map<String, Processor> ALL = new HashMap<>();
    static { ALL.put("upper", new Upper()); }
    static Processor of(String name) { return ALL.get(name); }
}
@RestController class StartedApi {
    private final String text; StartedApi() { this.text = greet("me"); } private String greet(String who) { return HELLO + who; }
    @GetMapping("/started") String started(String name) { Processors.of(name); new Token(); return HELLO + text; }
}
@interface Entity { } @interface PrePersist { } @interface PreDestroy { }
