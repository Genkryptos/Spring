package shop;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
@RestController @RequiredArgsConstructor
class OrderController implements OrderApi {
    private final OrderService service;
    private final OrderRepository repo;
    @Override public Order place(@Valid Order order) { return service.place(order); }
    @Override public java.util.List<Order> list() { return repo.findAll(); }
    @PreAuthorize("hasRole('ADMIN')") @DeleteMapping(Routes.BASE + "/orders/{id}") public void cancel(@PathVariable Long id) { service.cancel(id); }
}
