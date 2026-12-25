package shop;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.AliasFor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
@interface Composed {
    @EventListener(OrderCancelled.class) @interface AfterCancel { int order() default 0; }
    @RestController @RequestMapping("/admin") @interface AdminApi { }
    @RequestMapping(method = RequestMethod.POST) @interface Command { @AliasFor(annotation = RequestMapping.class, attribute = "path") String[] value() default {}; }
    @Command("/rebuild") @interface Rebuild { }
}
@Composed.AdminApi class AdminController {
    private final JdbcTemplate jdbc; AdminController(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    @Composed.Command("/orders/archive") void archive() { jdbc.update("insert into ARCHIVE select * from ORDERS"); }
    @Composed.Rebuild void rebuild() { jdbc.update("delete from REPORT"); }
    private boolean open; @GetMapping("/open") boolean isOpen() { return open; }
    @Composed.AfterCancel(order = 5) void refund() { jdbc.update("insert into REFUND values (1)"); }
}
