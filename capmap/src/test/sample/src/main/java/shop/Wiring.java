package shop;
import java.lang.annotation.*;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import org.springframework.web.bind.annotation.*;
/** Switched off: @Component is commented out, so this must not be listed as a flow. */
//@Component
class SwitchedOffTask { @Scheduled(fixedRate = 1000) void run() { } }
/** Created by a @Bean method instead of an annotation. */
class CleanupTask { @Scheduled(fixedRate = 2000) void clean() { } }
@Configuration class TaskConfig { @Bean CleanupTask cleanupTask() { return new CleanupTask(); } }
/** A project annotation built on @Component. */
@Component @Retention(RetentionPolicy.RUNTIME) @interface Job { }
@Job class ReportTask { @Scheduled(fixedRate = 3000) void report() { } }
/** Mapping on an abstract parent of a real controller. */
abstract class BaseController { @GetMapping("/ping") String ping() { return "ok"; } }
@RestController class StockController extends BaseController {
    @PostMapping("/stock") void take(@RequestParam int count) {
        Assert.notNull(count, "count is required");
        if (count > 100) { Checks.fail("Not enough stock"); }
        try { Integer.parseInt("1"); } catch (NumberFormatException e) { Checks.fail("Bad number"); }
        Checks.log("taken");
    }
}
final class Checks {
    static void fail(String message) { throw new IllegalStateException(message); }
    static void log(String message) { if (message == null) return; throw new IllegalStateException("not always"); }
}
