package shop;
import org.springframework.web.bind.annotation.*;
interface OrderApi {
    @PostMapping(path = Routes.ORDERS) Order place(@RequestBody Order order);
    @RequestMapping(value = {"/orders", "/legacy/orders"}, method = {RequestMethod.GET, RequestMethod.HEAD}) java.util.List<Order> list();
}
