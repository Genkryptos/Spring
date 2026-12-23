package shop;
import org.springframework.data.jpa.repository.*;
interface OrderRepository extends JpaRepository<Order, Long> {
    @Modifying @Query("update Order o set o.status = 'CANCELLED' where o.id = ?1") int markCancelled(Long id);
}
