package shop;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
@Component class Listeners {
    private final JdbcTemplate jdbc; Listeners(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    @KafkaListener(topics = Routes.TOPIC) void onCreated(Order o) { ship(o); }
    @EventListener void onCancelled(OrderCancelled e) { jdbc.update("delete from SHIPMENT where order_id = ?", e.id()); }
    @Scheduled(cron = "0 0 2 * * *") void nightly() { java.util.stream.Stream.of(1, 2).forEach(this::purge); }
    private void ship(Order o) { jdbc.update("insert into SHIPMENT values (?)", o.getId()); }
    private void purge(int days) { jdbc.update("delete from SHIPMENT where age > ?", days); }
    void forgotten() { }
}
