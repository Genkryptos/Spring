package messy;
import java.util.List;
import lombok.*;
import org.missing.Config;
import org.springframework.stereotype.*;
import org.springframework.web.bind.annotation.*;
import static org.missing.Other.HANDLER;
import static org.missing.Text.isBlank;

/** Shapes found in large real projects whose libraries are not on the classpath. Each once stopped the index or gave a false gap. */
@RestController class Messy extends org.missing.Base {
    private final Work work; private final Retry retry;
    Messy(Work work, Retry retry) { this.work = work; this.retry = retry; }
    // One method, two spellings of one path: one flow, not two with the same id
    @PostMapping({"", "/"}) void two() { work.one(); }
    // A generic Lombok getter, and the class of a primitive: each stopped the whole index
    @GetMapping("/crash") void crash(Page<String> page) { page.getFirst().compareTo("x"); Config.INSTANCE.load(); HANDLER.go(); boolean.class.getSimpleName(); if (Config.A.B.isOn()) base.run(); }
    // Lombok writes the methods of this interface
    @GetMapping("/lombok") String lombok(Named named) { named.setName("x"); return named.getName(); }
    // A lambda implements this interface; the call through it is no gap
    @GetMapping("/lambda") void lambda() { retry.run(() -> work.one()); retry.run(work::one); }
    // The compiler cannot choose, because a missing library gives the argument its type: either may run
    @GetMapping("/overload") void overload(List<Object> list) { page(base::findAll, z -> list.add(work.pick(z))); }
    private <T> void page(java.util.function.Supplier<org.missing.Page<T>> find, java.util.function.Consumer<T> each) { find.get().forEach(each); }
    // Lombok gives the argument its type, which the compiler cannot see: it would silently take the first overload
    @GetMapping("/argument") void argument(Parent p) { work.find(p.getName()); }
    @GetMapping("/plain") void plain() { new Nobody().call(null); }
}
@Service class Work {
    void find(Integer id) { all(); } void find(String name) { one(); }
    void one() { } static void all() { }
    String pick(String s) { one(); return s; } String pick(Integer i) { all(); return ""; }
}
@Service class Retry { interface Task { void run(); } void run(Task t) { t.run(); } }
interface Named { String getName(); void setName(String name); }
@Getter @Setter class Parent { private String name; }
class Child extends Parent implements Named { }
@Getter class Page<T extends Comparable<T>> { private T first; }
interface Unwritten { void go(); }
class Nobody { void call(Unwritten u) { u.go(); } }

/** Has no missing parent class, so an unknown method is not simply inherited. */
@RestController class Static {
    // A static import from a missing library is a library call
    @GetMapping("/static") boolean blank(String s) { return isBlank(s); }
}
/** match: the words are spread over many methods here, and together in one method in Small. */
@RestController class Big {
    @PostMapping("/big") void big() { a(); column(); tag(); stock(); }
    String a() { return "template"; } void column() { } void tag() { } void stock() { }
}
@RestController class Small {
    @PostMapping("/small") void small(String x) { check(x); }
    void check(String template) { String column = template, tag = column; if (tag == null) throw new IllegalArgumentException("stock"); }
}
/** Masking: the first two are only words about secrets, the last two are secrets. */
@RestController class Words {
    @GetMapping("/words") void words(java.util.Map<String, String> m) {
        if (m.isEmpty()) throw new TokenRefused("The token KEEP-sentence was refused");
        m.put("passwordStrengthMeter", "KEEP-flag"); m.put("resetPassword", "FAKE-put pass phrase");
        new org.missing.Token("FAKE-token"); m.get("Basic KEEP-header-text"); m.get("Basic FAKE1234567890abcd");
    }
}
class TokenRefused extends RuntimeException { TokenRefused(String s) { super(s); } }
