package messy;
import org.springframework.data.jpa.repository.*;
import org.springframework.web.bind.annotation.*;
/** What a repository method does is in its SQL, not in its name. */
@RestController class SqlApi {
    private final AlarmRepo alarms; SqlApi(AlarmRepo alarms) { this.alarms = alarms; }
    @PostMapping("/ack") void ack() { alarms.acknowledge(1); }
    @PostMapping("/close") void close() { alarms.closeAll(1); alarms.archive(1); }
    @PostMapping("/open") void open() { alarms.register(1); }
    @GetMapping("/removed") void removed() { alarms.removedToday(); alarms.countOpen(); }
}
@jakarta.persistence.Entity @jakarta.persistence.Table(name = "ALARM") class AlarmRow { }
interface AlarmRepo extends JpaRepository<AlarmRow, Long> {
    @Query(value = "SELECT acknowledge_alarm(:id, now())", nativeQuery = true) String acknowledge(long id);
    @Query(value = "INSERT INTO ALARM VALUES (:id)", nativeQuery = true) void register(long id);
    @Modifying @Query("update AlarmRow a set a.open = false where a.id = :id") void closeAll(long id);
    @Query(value = "with old as (select id from ALARM) delete from ALARM where id in (select id from old)", nativeQuery = true) void archive(long id);
    @Query("select a from AlarmRow a where a.removed = current_date") java.util.List<AlarmRow> removedToday();
    @Query("select count(a) from AlarmRow a") long countOpen();
}
